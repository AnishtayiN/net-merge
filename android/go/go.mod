module netmerge/netcore

go 1.25

// Upstream gVisor cannot be built by gomobile: pkg/tcpip/stack contains
// bridge_test.go whose external test package (bridge_test) does not match
// the package name, which gobind's test-aware package loading rejects.
// The SagerNet fork (used by sing-box and other Android networking apps)
// fixes that and rewrites its import path, so it is required directly.
require github.com/sagernet/gvisor v0.0.0-20250811.0-sing-box-mod.1
