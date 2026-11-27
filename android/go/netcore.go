// Package netcore is the TUN engine of NetMerge for Android.
//
// It takes the file descriptor of the Android VpnService TUN interface,
// terminates TCP/UDP with a userspace network stack (gVisor netstack) and
// forwards every flow to a local SOCKS5 server running in the Android app.
// The SOCKS server binds each outgoing socket to a physical network
// (Wi-Fi or mobile data), which is what actually merges the links:
// different connections travel over different links, exactly like the
// desktop net-merge distributes connections across adapters.
package netcore

import (
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/adapters/gonet"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/fdbased"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/icmp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
)

var (
	mu        sync.Mutex
	running   bool
	netStack  *stack.Stack
	proxyAddr string // 127.0.0.1:<port> of the app's SOCKS5 server
)

// Start brings the engine up on the given TUN fd. Returns "" on success or
// an error message. Safe to call again after Stop.
func Start(tunFd int, socksPort int) string {
	mu.Lock()
	defer mu.Unlock()
	if running {
		return "already running"
	}
	proxyAddr = fmt.Sprintf("127.0.0.1:%d", socksPort)

	linkEP, err := fdbased.New(&fdbased.Options{
		FDs: []int{tunFd},
		MTU: 1500,
	})
	if err != nil {
		return "tun endpoint: " + err.String()
	}

	s := stack.New(stack.Options{
		NetworkProtocols: []stack.NetworkProtocolFactory{
			ipv4.NewProtocol,
			ipv6.NewProtocol,
		},
		TransportProtocols: []stack.TransportProtocolFactory{
			tcp.NewProtocol,
			udp.NewProtocol,
			icmp.NewProtocol4,
			icmp.NewProtocol6,
		},
		HandleLocal: true,
	})
	if tcpipErr := s.CreateNIC(1, linkEP); tcpipErr != nil {
		return "nic: " + tcpipErr.String()
	}
	v4 := tcpip.ProtocolAddress{
		Protocol: ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4([4]byte{10, 10, 0, 2}).
			WithPrefix(),
	}
	if tcpipErr := s.AddProtocolAddress(1, v4, stack.AddressProperties{}); tcpipErr != nil {
		return "v4 addr: " + tcpipErr.String()
	}
	v6 := tcpip.ProtocolAddress{
		Protocol: ipv6.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom6([16]byte{
			0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2,
		}).WithPrefix(),
	}
	if tcpipErr := s.AddProtocolAddress(1, v6, stack.AddressProperties{}); tcpipErr != nil {
		return "v6 addr: " + tcpipErr.String()
	}
	s.SetPromiscuousMode(1, true)
	s.SetSpoofing(1, true)
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: 1},
		{Destination: header.IPv6EmptySubnet, NIC: 1},
	})

	tcpFwd := tcp.NewForwarder(s, 0, 65535, handleTCP)
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)
	udpFwd := udp.NewForwarder(s, handleUDP)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	// The fd-based link endpoint owns the TUN fd from here on.
	netStack = s
	running = true
	return ""
}

// Stop tears the engine down.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if !running {
		return
	}
	running = false
	if netStack != nil {
		netStack.Close()
		netStack = nil
	}
}

// IsRunning reports whether the engine is up.
func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return running
}

// ---------------- TCP ----------------

func handleTCP(r *tcp.ForwarderRequest) {
	id := r.ID()
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		r.Complete(true)
		return
	}
	r.Complete(false)
	conn := gonet.NewTCPConn(&wq, ep)
	target := net.JoinHostPort(id.LocalAddress.String(), fmt.Sprint(id.LocalPort))
	go relayTCP(conn, target)
}

func relayTCP(appConn net.Conn, target string) {
	defer appConn.Close()
	up, err := socksConnect(target)
	if err != nil {
		return
	}
	defer up.Close()
	done := make(chan struct{}, 2)
	go func() {
		io.Copy(up, appConn)
		done <- struct{}{}
	}()
	go func() {
		io.Copy(appConn, up)
		done <- struct{}{}
	}()
	<-done
}

// ---------------- UDP ----------------

func handleUDP(r *udp.ForwarderRequest) {
	id := r.ID()
	var wq waiter.Queue
	ep, err := r.CreateEndpoint(&wq)
	if err != nil {
		return
	}
	conn := gonet.NewUDPConn(netStack, &wq, ep)
	target := net.JoinHostPort(id.LocalAddress.String(), fmt.Sprint(id.LocalPort))
	go relayUDP(conn, target)
}

type udpAssoc struct {
	ctrl  net.Conn
	udp   *net.UDPConn
	relay *net.UDPAddr
}

func relayUDP(appConn *gonet.UDPConn, target string) {
	defer appConn.Close()
	assoc, err := socksUDPAssociate()
	if err != nil {
		return
	}
	defer assoc.ctrl.Close()
	defer assoc.udp.Close()

	// proxy -> app
	go func() {
		buf := make([]byte, 65535)
		for {
			assoc.udp.SetReadDeadline(time.Now().Add(90 * time.Second))
			n, err := assoc.udp.Read(buf)
			if err != nil {
				return
			}
			payload, perr := socksStripUDPHeader(buf[:n])
			if perr != nil {
				continue
			}
			if _, werr := appConn.Write(payload); werr != nil {
				return
			}
		}
	}()

	// app -> proxy
	buf := make([]byte, 65535)
	for {
		appConn.SetReadDeadline(time.Now().Add(90 * time.Second))
		n, err := appConn.Read(buf)
		if err != nil {
			return
		}
		packet, perr := socksWrapUDPHeader(target, buf[:n])
		if perr != nil {
			return
		}
		if _, werr := assoc.udp.Write(packet); werr != nil {
			return
		}
	}
}

// ---------------- SOCKS5 client ----------------

func socksHandshake(conn net.Conn) error {
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		return err
	}
	resp := make([]byte, 2)
	if _, err := io.ReadFull(conn, resp); err != nil {
		return err
	}
	if resp[0] != 0x05 || resp[1] != 0x00 {
		return fmt.Errorf("socks: bad greeting response %v", resp)
	}
	return nil
}

func socksEncodeAddr(host string) ([]byte, error) {
	ip := net.ParseIP(host)
	if ip == nil {
		// domain name
		if len(host) > 255 {
			return nil, fmt.Errorf("host too long")
		}
		out := []byte{0x03, byte(len(host))}
		return append(out, host...), nil
	}
	if v4 := ip.To4(); v4 != nil {
		return append([]byte{0x01}, v4...), nil
	}
	return append([]byte{0x04}, ip.To16()...), nil
}

func socksReadReply(conn net.Conn) (string, error) {
	head := make([]byte, 4)
	if _, err := io.ReadFull(conn, head); err != nil {
		return "", err
	}
	if head[0] != 0x05 {
		return "", fmt.Errorf("socks: bad version %d", head[0])
	}
	if head[1] != 0x00 {
		return "", fmt.Errorf("socks: request failed, code %d", head[1])
	}
	var addr string
	switch head[3] {
	case 0x01:
		b := make([]byte, 4)
		if _, err := io.ReadFull(conn, b); err != nil {
			return "", err
		}
		addr = net.IP(b).String()
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return "", err
		}
		b := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(conn, b); err != nil {
			return "", err
		}
		addr = string(b)
	case 0x04:
		b := make([]byte, 16)
		if _, err := io.ReadFull(conn, b); err != nil {
			return "", err
		}
		addr = net.IP(b).String()
	default:
		return "", fmt.Errorf("socks: bad atyp %d", head[3])
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(conn, pb); err != nil {
		return "", err
	}
	port := binary.BigEndian.Uint16(pb)
	return net.JoinHostPort(addr, fmt.Sprint(port)), nil
}

func socksConnect(target string) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := net.LookupPort("tcp", portStr)
	if err != nil {
		return nil, err
	}
	conn, err := net.DialTimeout("tcp", proxyAddr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	if err := socksHandshake(conn); err != nil {
		conn.Close()
		return nil, err
	}
	addrBytes, err := socksEncodeAddr(host)
	if err != nil {
		conn.Close()
		return nil, err
	}
	req := []byte{0x05, 0x01, 0x00}
	req = append(req, addrBytes...)
	var pb [2]byte
	binary.BigEndian.PutUint16(pb[:], uint16(port))
	req = append(req, pb[:]...)
	if _, err := conn.Write(req); err != nil {
		conn.Close()
		return nil, err
	}
	if _, err := socksReadReply(conn); err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

func socksUDPAssociate() (*udpAssoc, error) {
	ctrl, err := net.DialTimeout("tcp", proxyAddr, 15*time.Second)
	if err != nil {
		return nil, err
	}
	if err := socksHandshake(ctrl); err != nil {
		ctrl.Close()
		return nil, err
	}
	// UDP ASSOCIATE with 0.0.0.0:0
	req := []byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0}
	if _, err := ctrl.Write(req); err != nil {
		ctrl.Close()
		return nil, err
	}
	relayStr, err := socksReadReply(ctrl)
	if err != nil {
		ctrl.Close()
		return nil, err
	}
	relay, err := net.ResolveUDPAddr("udp", relayStr)
	if err != nil {
		ctrl.Close()
		return nil, err
	}
	// The proxy answers with its loopback relay address; dial it directly.
	udpConn, err := net.DialUDP("udp", nil, relay)
	if err != nil {
		ctrl.Close()
		return nil, err
	}
	return &udpAssoc{ctrl: ctrl, udp: udpConn, relay: relay}, nil
}

func socksWrapUDPHeader(target string, payload []byte) ([]byte, error) {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := net.LookupPort("udp", portStr)
	if err != nil {
		return nil, err
	}
	addrBytes, err := socksEncodeAddr(host)
	if err != nil {
		return nil, err
	}
	out := []byte{0x00, 0x00, 0x00}
	out = append(out, addrBytes...)
	var pb [2]byte
	binary.BigEndian.PutUint16(pb[:], uint16(port))
	out = append(out, pb[:]...)
	return append(out, payload...), nil
}

func socksStripUDPHeader(packet []byte) ([]byte, error) {
	if len(packet) < 4 {
		return nil, fmt.Errorf("short udp packet")
	}
	if packet[2] != 0x00 {
		return nil, fmt.Errorf("fragmented udp not supported")
	}
	off := 3
	switch packet[3] {
	case 0x01:
		off += 4
	case 0x03:
		if len(packet) < 5 {
			return nil, fmt.Errorf("short udp domain")
		}
		off += 1 + int(packet[4])
	case 0x04:
		off += 16
	default:
		return nil, fmt.Errorf("bad atyp %d", packet[3])
	}
	off += 2 // port
	if len(packet) < off {
		return nil, fmt.Errorf("short udp packet body")
	}
	return packet[off:], nil
}
