module netmerge/netcore

go 1.22

require gvisor.dev/gvisor v0.0.0-20251108002617-cd0901c24964

// Upstream gVisor cannot be built by gomobile: pkg/tcpip/stack contains
// bridge_test.go whose external test package (bridge_test) does not match
// the package name, which gobind's test-aware package loading rejects.
// The SagerNet fork is the standard gomobile-friendly gVisor used by
// sing-box and other Android networking apps.
replace gvisor.dev/gvisor => github.com/sagernet/gvisor v0.0.0-20250811.0-sing-box-mod.1
