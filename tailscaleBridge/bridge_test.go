package tsbridge

import (
	"bytes"
	"context"
	"encoding/json"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime/debug"
	"strconv"
	"strings"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

func TestEnsureWritableEnvDirsSetsMissingVars(t *testing.T) {
	tempBase := t.TempDir()
	keys := []string{"TS_LOGS_DIR", "HOME", "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "TMPDIR"}
	for _, key := range keys {
		t.Setenv(key, "")
	}

	ensureWritableEnvDirs(tempBase)

	for _, key := range keys {
		val := strings.TrimSpace(os.Getenv(key))
		if val == "" {
			t.Fatalf("expected env %s to be populated", key)
		}
		if !strings.HasPrefix(val, tempBase) {
			t.Fatalf("expected env %s=%q to live under %q", key, val, tempBase)
		}
		if !isWritableDir(val) {
			t.Fatalf("expected env %s=%q to be writable", key, val)
		}
	}
}

func TestWithRecoveryReturnsJson500InsteadOfDroppingStream(t *testing.T) {
	b := &Bridge{token: "testtoken123456"}
	handler := b.withRecovery(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		panic("simulated logpolicy.LogsDir failure")
	}))

	req := httptest.NewRequest(http.MethodPost, "/v1/start", bytes.NewBufferString("{}"))
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusInternalServerError {
		t.Fatalf("expected 500 status, got %d", rec.Code)
	}
	var payload map[string]string
	if err := json.Unmarshal(rec.Body.Bytes(), &payload); err != nil {
		t.Fatalf("expected valid JSON body, got %q (%v)", rec.Body.String(), err)
	}
	if !strings.Contains(payload["error"], "simulated logpolicy.LogsDir failure") {
		t.Fatalf("expected panic message in JSON error, got %q", payload["error"])
	}
}

func TestStartBridgeSetsEnvDirsAndRespondsToStatus(t *testing.T) {
	base := filepath.Join(t.TempDir(), "bridge")
	b, err := StartBridge(base)
	if err != nil {
		t.Fatalf("StartBridge failed: %v", err)
	}
	defer b.Close()

	req, err := http.NewRequest(http.MethodGet, "http://127.0.0.1:"+strconv.Itoa(b.ControlPort())+"/v1/status", nil)
	if err != nil {
		t.Fatalf("NewRequest: %v", err)
	}
	req.Header.Set("X-Nuvio-Bridge-Token", b.Token())
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("status request failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 status, got %d", resp.StatusCode)
	}
}

func TestStartServerSafelyRecoversPanicAndLogsStack(t *testing.T) {
	b := &Bridge{}
	var nilSrv *tsnet.Server
	err := b.startServerSafely(nilSrv)
	if err == nil {
		t.Fatalf("expected panic to be converted into non-nil error")
	}
	if !strings.Contains(err.Error(), "tailscale panic:") {
		t.Fatalf("expected panic prefix in error, got %v", err)
	}
	if len(b.snapshotLogs()) == 0 {
		t.Fatalf("expected panic stack trace to be captured in bridge logs")
	}
}

func TestResolveTailscalePeerIPAndTargetMatching(t *testing.T) {
	b := &Bridge{}
	peers := []PeerInfo{
		{HostName: "Home Server", DNSName: "home-server.tail123.ts.net.", TailscaleIP: "100.64.0.10", Online: false},
		{HostName: "Home Server", DNSName: "home-server.tail123.ts.net.", TailscaleIP: "100.64.0.20", Online: true},
	}

	if got := normalizeTailscalePeerName("  Home_Server.local. "); got != "home-server" {
		t.Fatalf("expected normalized name home-server, got %q", got)
	}
	for _, query := range []string{"home-server", "Home Server", "home_server.local", "HOME-SERVER.LOCAL.", "home-server.tail123.ts.net"} {
		if !b.isTailscaleTarget(query, peers) {
			t.Fatalf("expected %q to match tailscale target", query)
		}
		if got := resolveTailscalePeerIP(query, peers); got != "100.64.0.20" {
			t.Fatalf("expected %q to resolve to 100.64.0.20, got %q", query, got)
		}
	}
	if got := b.resolveAddressWithPeers("Home Server:445", peers); got != "100.64.0.20:445" {
		t.Fatalf("expected resolved address 100.64.0.20:445, got %q", got)
	}
	if b.isTailscaleTarget("192.168.1.50", peers) {
		t.Fatalf("expected LAN IP not to match tailscale target")
	}
}

func TestApplyDefaultMemoryLimitRespectsEnvAndAppliesFallback(t *testing.T) {
	prev := debug.SetMemoryLimit(math.MaxInt64)
	defer debug.SetMemoryLimit(prev)

	t.Setenv("GOMEMLIMIT", "")
	applied := applyDefaultMemoryLimit(48 << 20)
	if applied != 48<<20 {
		t.Fatalf("expected default memory limit 48MiB, got %d", applied)
	}
	if got := debug.SetMemoryLimit(-1); got != 48<<20 {
		t.Fatalf("expected runtime memory limit to be 48MiB, got %d", got)
	}

	// Existing explicit limit must not be overwritten.
	if second := applyDefaultMemoryLimit(64 << 20); second != 48<<20 {
		t.Fatalf("expected existing limit 48MiB to be preserved, got %d", second)
	}

	// Explicit GOMEMLIMIT env var prevents overriding unlimited runtime limit.
	debug.SetMemoryLimit(math.MaxInt64)
	t.Setenv("GOMEMLIMIT", "32MiB")
	if envRespected := applyDefaultMemoryLimit(64 << 20); envRespected != math.MaxInt64 {
		t.Fatalf("expected GOMEMLIMIT env var to skip default override, got %d", envRespected)
	}
}

type panickingConn struct{}

func (panickingConn) Read([]byte) (int, error)       { panic("simulated socks5 read panic") }
func (panickingConn) Write([]byte) (int, error)      { panic("simulated socks5 write panic") }
func (panickingConn) Close() error                   { return nil }
func (panickingConn) LocalAddr() net.Addr            { return &net.TCPAddr{} }
func (panickingConn) RemoteAddr() net.Addr           { return &net.TCPAddr{} }
func (panickingConn) SetDeadline(time.Time) error    { return nil }
func (panickingConn) SetReadDeadline(time.Time) error  { return nil }
func (panickingConn) SetWriteDeadline(time.Time) error { return nil }

func TestBackgroundGoroutinePanicRecovery(t *testing.T) {
	b := &Bridge{}

	// handleSocks5Conn must recover panics instead of crashing the process.
	b.handleSocks5Conn(panickingConn{})
	logs := strings.Join(b.snapshotLogs(), "\n")
	if !strings.Contains(logs, "recovered panic in handleSocks5Conn") {
		t.Fatalf("expected socks5 panic to be recovered and logged, got logs: %q", logs)
	}

	// monitorTailscale must recover panics on nil server instead of crashing the process.
	b.monitorTailscale(context.Background(), nil)
	logs = strings.Join(b.snapshotLogs(), "\n")
	if !strings.Contains(logs, "recovered panic in monitorTailscale") {
		t.Fatalf("expected monitorTailscale panic to be recovered and logged, got logs: %q", logs)
	}
}

func TestProbeEndpointAndLastDialError(t *testing.T) {
	base := filepath.Join(t.TempDir(), "bridge-probe")
	b, err := StartBridge(base)
	if err != nil {
		t.Fatalf("StartBridge failed: %v", err)
	}
	defer b.Close()

	body := bytes.NewBufferString(`{"host":"100.64.0.42","port":445}`)
	req, err := http.NewRequest(http.MethodPost, "http://127.0.0.1:"+strconv.Itoa(b.ControlPort())+"/v1/probe", body)
	if err != nil {
		t.Fatalf("NewRequest: %v", err)
	}
	req.Header.Set("X-Nuvio-Bridge-Token", b.Token())
	req.Header.Set("Content-Type", "application/json")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("probe request failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 from /v1/probe, got %d", resp.StatusCode)
	}
	var probeResp map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&probeResp); err != nil {
		t.Fatalf("decode probe response: %v", err)
	}
	if ok, _ := probeResp["ok"].(bool); ok {
		t.Fatalf("expected ok=false when tailscale not started, got %v", probeResp)
	}
	if got, _ := probeResp["resolvedAddr"].(string); got != "100.64.0.42:445" {
		t.Fatalf("expected resolvedAddr 100.64.0.42:445, got %q", got)
	}
	snap := b.Snapshot()
	if !strings.Contains(snap.LastDialError, "tailscale is not started") {
		t.Fatalf("expected lastDialError recorded in status snapshot, got %q", snap.LastDialError)
	}
}

func TestMapSocks5DialErrorCodes(t *testing.T) {
	cases := []struct {
		err  error
		want byte
	}{
		{context.DeadlineExceeded, 0x06},
		{net.ErrClosed, 0x01},
		{&net.OpError{Err: syscallErr("network is unreachable")}, 0x03},
		{&net.OpError{Err: syscallErr("no such host")}, 0x04},
		{&net.OpError{Err: syscallErr("connection refused")}, 0x05},
		{&net.OpError{Err: syscallErr("i/o timeout")}, 0x06},
	}
	for _, tc := range cases {
		if got := mapSocks5DialError(tc.err); got != tc.want {
			t.Fatalf("mapSocks5DialError(%v) = 0x%02x, want 0x%02x", tc.err, got, tc.want)
		}
	}
}

type syscallErr string

func (e syscallErr) Error() string { return string(e) }

func TestIfaceAddrsHaveNonLoopbackIP(t *testing.T) {
	if ifaceAddrsHaveNonLoopbackIP(nil) {
		t.Fatalf("expected nil addrs to return false")
	}
	loopback := []net.Addr{&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)}}
	if ifaceAddrsHaveNonLoopbackIP(loopback) {
		t.Fatalf("expected loopback-only addrs to return false")
	}
	unspec := []net.Addr{&net.IPNet{IP: net.IPv4zero, Mask: net.CIDRMask(0, 32)}}
	if ifaceAddrsHaveNonLoopbackIP(unspec) {
		t.Fatalf("expected unspecified addr to return false")
	}
	lan := []net.Addr{&net.IPNet{IP: net.IPv4(192, 168, 1, 10), Mask: net.CIDRMask(24, 32)}}
	if !ifaceAddrsHaveNonLoopbackIP(lan) {
		t.Fatalf("expected LAN IPv4 addr to return true")
	}
}

func TestHandleSmbReadBinaryMethodAndSizeLimits(t *testing.T) {
	b := &Bridge{token: "tok"}
	getReq := httptest.NewRequest(http.MethodGet, "/v1/smb/read-binary", nil)
	getRec := httptest.NewRecorder()
	b.handleSmbReadBinary(getRec, getReq)
	if getRec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("expected 405 for GET /v1/smb/read-binary, got %d", getRec.Code)
	}

	if got := clampBinaryMaxBytes(0); got != maxBinaryReadBytes {
		t.Fatalf("expected default maxBinaryReadBytes %d, got %d", maxBinaryReadBytes, got)
	}
	if got := clampBinaryMaxBytes(maxBinaryReadBytes + 1024); got != maxBinaryReadBytes {
		t.Fatalf("expected oversized maxBytes clamped to %d, got %d", maxBinaryReadBytes, got)
	}
	if got := clampBinaryMaxBytes(1024); got != 1024 {
		t.Fatalf("expected valid maxBytes 1024 preserved, got %d", got)
	}

	exact, exceeded, err := readBinaryLimited(bytes.NewReader(make([]byte, 16)), 16)
	if err != nil || exceeded || len(exact) != 16 {
		t.Fatalf("expected exact-size read ok, got len=%d exceeded=%v err=%v", len(exact), exceeded, err)
	}
	_, exceeded, err = readBinaryLimited(bytes.NewReader(make([]byte, 17)), 16)
	if err != nil || !exceeded {
		t.Fatalf("expected oversized read to flag exceeded=true, got exceeded=%v err=%v", exceeded, err)
	}
}

func TestIPv6BracketStrippingAndPerHostDialErrors(t *testing.T) {
	if got := formatHostPort("[fd7a:115c:a1e0::1]", 445); got != "[fd7a:115c:a1e0::1]:445" {
		t.Fatalf("expected properly bracketed IPv6 host:port, got %q", got)
	}
	if got := joinCleanHostPort("  [fd7a:115c:a1e0::2]  ", 0); got != "[fd7a:115c:a1e0::2]:445" {
		t.Fatalf("expected joinCleanHostPort default port & single brackets, got %q", got)
	}
	peers := []PeerInfo{
		{
			HostName:    "v6nas",
			DNSName:     "v6nas.tail123.ts.net.",
			TailscaleIP: "[fd7a:115c:a1e0::1]",
			AllIPs:      []string{"[fd7a:115c:a1e0::1]", "100.64.0.99"},
			Online:      true,
		},
	}
	cands := resolveCandidateAddresses("v6nas:445", peers)
	if len(cands) < 2 || cands[0] != "100.64.0.99:445" || cands[1] != "[fd7a:115c:a1e0::1]:445" {
		t.Fatalf("unexpected candidates: %v", cands)
	}

	b := &Bridge{}
	if got := b.resolveAddressWithPeers("v6nas:445", peers); got != "[fd7a:115c:a1e0::1]:445" {
		t.Fatalf("expected resolveAddressWithPeers to avoid double brackets, got %q", got)
	}
	b.recordDialError("100.64.0.10:445", syscallErr("timeout"))
	b.recordDialError("100.64.0.20:445", syscallErr("refused"))
	b.clearDialErrorFor("100.64.0.20:445")
	if got := b.LastDialErrorFor("100.64.0.10:445"); !strings.Contains(got, "timeout") {
		t.Fatalf("expected clearing host B not to wipe host A error, got %q", got)
	}
	if got := b.Snapshot().LastDialError; !strings.Contains(got, "timeout") {
		t.Fatalf("expected snapshot LastDialError to retain remaining host error, got %q", got)
	}
	if err := b.StopTailscale(); err != nil {
		t.Fatalf("StopTailscale failed: %v", err)
	}
	if got := b.LastDialErrorFor("100.64.0.10:445"); got != "" {
		t.Fatalf("expected StopTailscale to clear per-host dial errors, got %q", got)
	}
	if got := b.Snapshot().LastDialError; got != "" {
		t.Fatalf("expected LastDialError empty after StopTailscale, got %q", got)
	}
}
