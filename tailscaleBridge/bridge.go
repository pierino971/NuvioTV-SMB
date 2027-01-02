package tsbridge

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runtime/debug"
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/tsnet"
)

type PeerInfo struct {
	HostName    string   `json:"hostName"`
	DNSName     string   `json:"dnsName"`
	TailscaleIP string   `json:"tailscaleIp"`
	AllIPs      []string `json:"allIps,omitempty"`
	Online      bool     `json:"online"`
	OS          string   `json:"os"`
	Routes      []string `json:"routes,omitempty"`
}

type StatusSnapshot struct {
	State         string     `json:"state"`
	AuthURL       string     `json:"authUrl,omitempty"`
	SelfIP        string     `json:"selfIp,omitempty"`
	Hostname      string     `json:"hostname,omitempty"`
	TailnetName   string     `json:"tailnetName,omitempty"`
	SocksPort     int        `json:"socksPort"`
	Peers         []PeerInfo `json:"peers"`
	Error         string     `json:"error,omitempty"`
	LastDialError string     `json:"lastDialError,omitempty"`
	RecentLogs    []string   `json:"recentLogs,omitempty"`
}

const (
	maxRecentLogs                = 120
	defaultBridgeMemoryLimitByte = 64 << 20 // 64 MiB soft Go heap cap if GOMEMLIMIT is unset
)

func init() {
	configureDefaultMemoryLimit()
}

func configureDefaultMemoryLimit() int64 {
	return applyDefaultMemoryLimit(defaultBridgeMemoryLimitByte)
}

func applyDefaultMemoryLimit(limitBytes int64) int64 {
	if limitBytes <= 0 {
		return debug.SetMemoryLimit(-1)
	}
	if strings.TrimSpace(os.Getenv("GOMEMLIMIT")) != "" {
		return debug.SetMemoryLimit(-1)
	}
	current := debug.SetMemoryLimit(-1)
	if current == math.MaxInt64 {
		debug.SetMemoryLimit(limitBytes)
		return limitBytes
	}
	return current
}

type Bridge struct {
	token           string
	defaultStateDir string
	controlListener net.Listener
	socksListener   net.Listener
	controlPort     int
	socksPort       int
	httpServer      *http.Server

	mu          sync.RWMutex
	tsServer    *tsnet.Server
	watchCancel context.CancelFunc
	stateDir    string
	hostname    string
	state       string
	authURL     string
	selfIP          string
	tailnetName     string
	lastError       string
	lastDialError   string
	lastDialErrors  map[string]string
	peers           []PeerInfo
	closed          bool
	routeAllApplied atomic.Bool

	logMu      sync.Mutex
	recentLogs []string

	streamsMu sync.RWMutex
	streams   map[string]smbStreamEntry
}

func (b *Bridge) appendLog(format string, args ...any) {
	msg := strings.TrimSpace(fmt.Sprintf(format, args...))
	if msg == "" {
		return
	}
	entry := time.Now().Format("15:04:05") + " " + msg
	b.logMu.Lock()
	b.recentLogs = append(b.recentLogs, entry)
	if len(b.recentLogs) > maxRecentLogs {
		trim := len(b.recentLogs) - maxRecentLogs
		copy(b.recentLogs, b.recentLogs[trim:])
		b.recentLogs = b.recentLogs[:maxRecentLogs]
	}
	b.logMu.Unlock()
}

func (b *Bridge) logPanic(source string, recovered any) {
	if b == nil {
		return
	}
	stack := string(debug.Stack())
	b.appendLog("recovered panic in %s: %v\n%s", source, recovered, stack)
}

func (b *Bridge) snapshotLogs() []string {
	b.logMu.Lock()
	defer b.logMu.Unlock()
	if len(b.recentLogs) == 0 {
		return nil
	}
	out := make([]string, len(b.recentLogs))
	copy(out, b.recentLogs)
	return out
}

func ensureWritableEnvDirs(baseDir string) {
	root := strings.TrimSpace(baseDir)
	if root == "" {
		root = filepath.Join(os.TempDir(), "nuvio-tailscale")
	}
	_ = os.MkdirAll(root, 0o700)

	subdirs := []struct {
		env  string
		name string
	}{
		{"TS_LOGS_DIR", "logs"},
		{"HOME", "home"},
		{"XDG_CACHE_HOME", "cache"},
		{"XDG_CONFIG_HOME", "config"},
		{"TMPDIR", "tmp"},
	}
	for _, entry := range subdirs {
		dir := filepath.Join(root, entry.name)
		_ = os.MkdirAll(dir, 0o700)
		current := strings.TrimSpace(os.Getenv(entry.env))
		if current == "" || !isWritableDir(current) {
			_ = os.Setenv(entry.env, dir)
		}
	}
}

func isWritableDir(path string) bool {
	info, err := os.Stat(path)
	if err != nil || !info.IsDir() {
		return false
	}
	f, err := os.CreateTemp(path, ".nuvio-probe-*")
	if err != nil {
		return false
	}
	name := f.Name()
	_ = f.Close()
	_ = os.Remove(name)
	return true
}

type bridgeLogWriter struct {
	b *Bridge
}

func (w *bridgeLogWriter) Write(p []byte) (int, error) {
	if w != nil && w.b != nil {
		w.b.appendLog("http: %s", string(p))
	}
	return len(p), nil
}

func StartBridge(defaultStateDir string) (*Bridge, error) {
	configureDefaultMemoryLimit()
	ensureWritableEnvDirs(defaultStateDir)
	tokenBytes := make([]byte, 32)
	if _, err := rand.Read(tokenBytes); err != nil {
		return nil, fmt.Errorf("generate bridge token: %w", err)
	}
	controlLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, fmt.Errorf("bind control listener: %w", err)
	}
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		_ = controlLn.Close()
		return nil, fmt.Errorf("bind socks listener: %w", err)
	}

	b := &Bridge{
		token:           hex.EncodeToString(tokenBytes),
		defaultStateDir: strings.TrimSpace(defaultStateDir),
		controlListener: controlLn,
		socksListener:   socksLn,
		controlPort:     controlLn.Addr().(*net.TCPAddr).Port,
		socksPort:       socksLn.Addr().(*net.TCPAddr).Port,
		state:           "stopped",
		peers:           []PeerInfo{},
		streams:         make(map[string]smbStreamEntry),
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/v1/status", b.requireAuth(b.handleStatus))
	mux.HandleFunc("/v1/start", b.requireAuth(b.handleStart))
	mux.HandleFunc("/v1/stop", b.requireAuth(b.handleStop))
	mux.HandleFunc("/v1/logout", b.requireAuth(b.handleLogout))
	mux.HandleFunc("/v1/probe", b.requireAuth(b.handleProbe))
	mux.HandleFunc("/v1/smb/test", b.requireAuth(b.handleSmbTest))
	mux.HandleFunc("/v1/smb/list", b.requireAuth(b.handleSmbList))
	mux.HandleFunc("/v1/smb/read-text", b.requireAuth(b.handleSmbReadText))
	mux.HandleFunc("/v1/smb/read-binary", b.requireAuth(b.handleSmbReadBinary))
	mux.HandleFunc("/v1/smb/list-shares", b.requireAuth(b.handleSmbListShares))
	mux.HandleFunc("/v1/smb/open-stream", b.requireAuth(b.handleSmbOpenStream))
	mux.HandleFunc("/v1/smb/release-stream", b.requireAuth(b.handleSmbReleaseStream))
	mux.HandleFunc("/v1/smb/release-connection", b.requireAuth(b.handleSmbReleaseConnection))
	mux.HandleFunc("/v1/smb/stream/", b.handleSmbStream)

	b.httpServer = &http.Server{
		Handler:           b.withRecovery(mux),
		ReadHeaderTimeout: 15 * time.Second,
		ErrorLog:          log.New(&bridgeLogWriter{b: b}, "", 0),
	}

	go func() {
		defer func() {
			if r := recover(); r != nil {
				b.logPanic("httpServer.Serve", r)
			}
		}()
		_ = b.httpServer.Serve(controlLn)
	}()
	go b.serveSocks5()

	return b, nil
}

func (b *Bridge) ControlPort() int { return b.controlPort }
func (b *Bridge) SocksPort() int   { return b.socksPort }
func (b *Bridge) Token() string    { return b.token }

func (b *Bridge) Close() error {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return nil
	}
	b.closed = true
	b.mu.Unlock()

	_ = b.StopTailscale()
	if b.httpServer != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_ = b.httpServer.Shutdown(ctx)
		cancel()
	}
	_ = b.controlListener.Close()
	_ = b.socksListener.Close()
	return nil
}

func (b *Bridge) StartTailscale(stateDir, hostname, authKey string) error {
	b.mu.Lock()
	if b.closed {
		b.mu.Unlock()
		return errors.New("bridge is closed")
	}
	if b.tsServer != nil {
		b.mu.Unlock()
		return nil
	}

	resolvedDir := strings.TrimSpace(stateDir)
	if resolvedDir == "" {
		resolvedDir = b.defaultStateDir
	}
	if resolvedDir == "" {
		if cfg, err := os.UserConfigDir(); err == nil && cfg != "" {
			resolvedDir = filepath.Join(cfg, "nuvio", "tailscale")
		} else {
			resolvedDir = filepath.Join(os.TempDir(), "nuvio-tailscale")
		}
	}
	_ = os.MkdirAll(resolvedDir, 0o700)
	ensureWritableEnvDirs(resolvedDir)

	resolvedHost := sanitizeHostname(hostname)
	srv := &tsnet.Server{
		Hostname: resolvedHost,
		Dir:      resolvedDir,
		AuthKey:  strings.TrimSpace(authKey),
		Logf:     b.appendLog,
	}

	ctx, cancel := context.WithCancel(context.Background())
	b.tsServer = srv
	b.watchCancel = cancel
	b.stateDir = resolvedDir
	b.hostname = resolvedHost
	b.state = "starting"
	b.authURL = ""
	b.lastError = ""
	b.mu.Unlock()

	startErr := b.startServerSafely(srv)
	if startErr != nil {
		cancel()
		_ = srv.Close()
		b.mu.Lock()
		if b.tsServer == srv {
			b.tsServer = nil
			b.watchCancel = nil
			b.state = "error"
			b.lastError = startErr.Error()
		}
		b.mu.Unlock()
		return startErr
	}

	go b.monitorTailscale(ctx, srv)
	return nil
}

func (b *Bridge) startServerSafely(srv *tsnet.Server) (err error) {
	defer func() {
		if r := recover(); r != nil {
			stack := string(debug.Stack())
			err = fmt.Errorf("tailscale panic: %v", r)
			b.appendLog("tailscale start panic: %v\n%s", r, stack)
		}
	}()
	return srv.Start()
}

func (b *Bridge) StopTailscale() error {
	b.mu.Lock()
	cancel := b.watchCancel
	srv := b.tsServer
	b.watchCancel = nil
	b.tsServer = nil
	b.state = "stopped"
	b.authURL = ""
	b.selfIP = ""
	b.tailnetName = ""
	b.lastError = ""
	b.lastDialError = ""
	b.lastDialErrors = nil
	b.peers = []PeerInfo{}
	b.routeAllApplied.Store(false)
	b.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if srv != nil {
		return srv.Close()
	}
	return nil
}

func (b *Bridge) LogoutTailscale(ctx context.Context) error {
	b.mu.RLock()
	srv := b.tsServer
	dir := b.stateDir
	if dir == "" {
		dir = b.defaultStateDir
	}
	b.mu.RUnlock()

	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			_ = lc.Logout(ctx)
		}
	}
	_ = b.StopTailscale()
	if dir != "" {
		_ = os.RemoveAll(dir)
		_ = os.MkdirAll(dir, 0o700)
	}
	return nil
}

func (b *Bridge) monitorTailscale(ctx context.Context, srv *tsnet.Server) {
	defer func() {
		if r := recover(); r != nil {
			b.logPanic("monitorTailscale", r)
			b.mu.Lock()
			if b.tsServer == srv {
				b.lastError = fmt.Sprintf("monitor panic: %v", r)
			}
			b.mu.Unlock()
		}
	}()
	lc, err := srv.LocalClient()
	if err != nil {
		b.mu.Lock()
		if b.tsServer == srv {
			b.state = "error"
			b.lastError = err.Error()
		}
		b.mu.Unlock()
		return
	}

	// Accept subnet routes advertised by peers on the same tailnet across all platforms
	// (tsnet defaults RouteAll=false on macOS and Linux, which blocks reaching remote LAN IPs
	// such as 192.168.x.y via a Tailscale subnet router). Retry once connected in case
	// preferences were not persisted prior to initial login.
	b.tryApplyRouteAll(ctx, srv)

	refresh := func() {
		statusCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
		defer cancel()
		st, err := lc.Status(statusCtx)
		if err != nil {
			if ctx.Err() == nil {
				b.mu.Lock()
				if b.tsServer == srv {
					b.lastError = err.Error()
				}
				b.mu.Unlock()
			}
			return
		}

		mappedState := "starting"
		switch st.BackendState {
		case "Running":
			mappedState = "connected"
			if !b.routeAllApplied.Load() {
				b.tryApplyRouteAll(ctx, srv)
			}
		case "NeedsLogin", "NeedsMachineAuth":
			mappedState = "needs_login"
			b.routeAllApplied.Store(false)
		case "Stopped", "NoState":
			mappedState = "stopped"
			b.routeAllApplied.Store(false)
		}

		var selfIP string
		if len(st.TailscaleIPs) > 0 {
			selfIP = st.TailscaleIPs[0].String()
		} else if st.Self != nil && len(st.Self.TailscaleIPs) > 0 {
			selfIP = st.Self.TailscaleIPs[0].String()
		}

		var tailnetName string
		if st.CurrentTailnet != nil {
			tailnetName = st.CurrentTailnet.Name
		}

		peers := make([]PeerInfo, 0, len(st.Peer))
		for _, p := range st.Peer {
			if p == nil || len(p.TailscaleIPs) == 0 {
				continue
			}
			var ip string
			allIPs := make([]string, 0, len(p.TailscaleIPs))
			for _, candidate := range p.TailscaleIPs {
				allIPs = append(allIPs, candidate.String())
				if ip == "" && candidate.Is4() {
					ip = candidate.String()
				}
			}
			if ip == "" {
				ip = p.TailscaleIPs[0].String()
			}
			var routes []string
			if p.PrimaryRoutes != nil && p.PrimaryRoutes.Len() > 0 {
				routes = make([]string, 0, p.PrimaryRoutes.Len())
				for i := 0; i < p.PrimaryRoutes.Len(); i++ {
					pfx := p.PrimaryRoutes.At(i)
					if pfx.IsValid() && pfx.Bits() > 0 {
						routes = append(routes, pfx.String())
					}
				}
			}
			peers = append(peers, PeerInfo{
				HostName:    p.HostName,
				DNSName:     strings.TrimSuffix(p.DNSName, "."),
				TailscaleIP: ip,
				AllIPs:      allIPs,
				Online:      p.Online,
				OS:          p.OS,
				Routes:      routes,
			})
		}
		sort.Slice(peers, func(i, j int) bool {
			if peers[i].Online != peers[j].Online {
				return peers[i].Online
			}
			return strings.ToLower(peers[i].HostName) < strings.ToLower(peers[j].HostName)
		})

		b.mu.Lock()
		if b.tsServer == srv {
			b.state = mappedState
			if st.AuthURL != "" {
				b.authURL = st.AuthURL
			} else if mappedState == "connected" {
				b.authURL = ""
			}
			b.selfIP = selfIP
			b.tailnetName = tailnetName
			b.peers = peers
			if mappedState == "connected" {
				b.lastError = ""
			}
		}
		b.mu.Unlock()
	}

	refresh()

	go func() {
		defer func() {
			if r := recover(); r != nil {
				b.logPanic("WatchIPNBus", r)
			}
		}()
		watcher, err := lc.WatchIPNBus(ctx, 0)
		if err != nil {
			return
		}
		defer watcher.Close()
		for {
			n, err := watcher.Next()
			if err != nil {
				return
			}
			if n.BrowseToURL != nil && *n.BrowseToURL != "" {
				b.mu.Lock()
				if b.tsServer == srv {
					b.authURL = *n.BrowseToURL
					if b.state != "connected" {
						b.state = "needs_login"
					}
				}
				b.mu.Unlock()
			}
			if n.ErrMessage != nil && *n.ErrMessage != "" {
				b.mu.Lock()
				if b.tsServer == srv {
					b.lastError = *n.ErrMessage
				}
				b.mu.Unlock()
			}
			refresh()
		}
	}()

	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			refresh()
		}
	}
}

func (b *Bridge) tryApplyRouteAll(ctx context.Context, srv *tsnet.Server) bool {
	if srv == nil {
		return false
	}
	lc, err := srv.LocalClient()
	if err != nil {
		return false
	}
	prefsCtx, prefsCancel := context.WithTimeout(ctx, 4*time.Second)
	defer prefsCancel()
	if _, err := lc.EditPrefs(prefsCtx, &ipn.MaskedPrefs{
		Prefs:       ipn.Prefs{RouteAll: true},
		RouteAllSet: true,
	}); err == nil {
		b.routeAllApplied.Store(true)
		return true
	}
	return false
}

func normalizeDialErrorHost(target string) string {
	host, _, err := net.SplitHostPort(target)
	if err != nil {
		host = target
	}
	return strings.TrimSuffix(strings.ToLower(strings.TrimSpace(strings.Trim(host, "[]"))), ".")
}

func joinCleanHostPort(host string, port int) string {
	if port <= 0 {
		port = 445
	}
	clean := strings.TrimSpace(strings.Trim(strings.TrimSpace(host), "[]"))
	return net.JoinHostPort(clean, strconv.Itoa(port))
}

func (b *Bridge) recordDialError(target string, err error) {
	if err == nil {
		return
	}
	msg := strings.TrimSpace(fmt.Sprintf("%s: %v", target, err))
	hostKey := normalizeDialErrorHost(target)
	b.mu.Lock()
	if b.lastDialErrors == nil {
		b.lastDialErrors = make(map[string]string)
	}
	if hostKey != "" {
		b.lastDialErrors[hostKey] = msg
	}
	b.lastDialError = msg
	b.mu.Unlock()
}

func (b *Bridge) clearDialError() {
	b.mu.Lock()
	b.lastDialError = ""
	b.lastDialErrors = nil
	b.mu.Unlock()
}

func (b *Bridge) clearDialErrorFor(target string) {
	hostKey := normalizeDialErrorHost(target)
	b.mu.Lock()
	if hostKey != "" && b.lastDialErrors != nil {
		if prev, ok := b.lastDialErrors[hostKey]; ok {
			delete(b.lastDialErrors, hostKey)
			if b.lastDialError == prev {
				b.lastDialError = ""
				for _, remaining := range b.lastDialErrors {
					b.lastDialError = remaining
					break
				}
			}
		}
	}
	if len(b.lastDialErrors) == 0 {
		b.lastDialError = ""
	}
	b.mu.Unlock()
}

func (b *Bridge) LastDialErrorFor(target string) string {
	hostKey := normalizeDialErrorHost(target)
	b.mu.RLock()
	defer b.mu.RUnlock()
	if hostKey != "" && b.lastDialErrors != nil {
		if msg, ok := b.lastDialErrors[hostKey]; ok {
			return msg
		}
	}
	return b.lastDialError
}

func (b *Bridge) Snapshot() StatusSnapshot {
	b.mu.RLock()
	peersCopy := make([]PeerInfo, len(b.peers))
	copy(peersCopy, b.peers)
	snap := StatusSnapshot{
		State:         b.state,
		AuthURL:       b.authURL,
		SelfIP:        b.selfIP,
		Hostname:      b.hostname,
		TailnetName:   b.tailnetName,
		SocksPort:     b.socksPort,
		Peers:         peersCopy,
		Error:         b.lastError,
		LastDialError: b.lastDialError,
	}
	b.mu.RUnlock()
	snap.RecentLogs = b.snapshotLogs()
	return snap
}

func resolveCandidateAddresses(address string, peers []PeerInfo) []string {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return []string{address}
	}
	trimmed := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(strings.Trim(host, "[]"))), ".")
	if trimmed == "" {
		return []string{address}
	}
	seen := make(map[string]struct{}, 4)
	var v4, v6, other []string
	addAddr := func(candidate string) {
		c := strings.TrimSpace(strings.Trim(strings.TrimSpace(candidate), "[]"))
		if c == "" {
			return
		}
		joined := net.JoinHostPort(c, port)
		if _, ok := seen[joined]; ok {
			return
		}
		seen[joined] = struct{}{}
		if parsed, parseErr := netip.ParseAddr(c); parseErr == nil {
			if parsed.Unmap().Is4() {
				v4 = append(v4, joined)
			} else {
				v6 = append(v6, joined)
			}
		} else {
			other = append(other, joined)
		}
	}

	if _, parseErr := netip.ParseAddr(trimmed); parseErr != nil {
		for _, onlineFirst := range []bool{true, false} {
			for _, p := range peers {
				if p.Online != onlineFirst || !matchesPeerName(p, trimmed) {
					continue
				}
				for _, ip := range p.AllIPs {
					addAddr(ip)
				}
				if p.TailscaleIP != "" {
					addAddr(p.TailscaleIP)
				}
			}
		}
	}
	addAddr(host)
	out := make([]string, 0, len(v4)+len(v6)+len(other))
	out = append(out, v4...)
	out = append(out, v6...)
	out = append(out, other...)
	return out
}

func (b *Bridge) DialTailscaleOnly(ctx context.Context, network, address string) (net.Conn, error) {
	b.mu.RLock()
	srv := b.tsServer
	peers := b.peers
	b.mu.RUnlock()
	if srv == nil {
		err := errors.New("tailscale is not started")
		b.recordDialError(address, err)
		return nil, err
	}
	candidates := resolveCandidateAddresses(address, peers)
	dialCandidates := func(label string) (net.Conn, error) {
		var dialErr error
		deadline, hasDeadline := ctx.Deadline()
		for i, candidate := range candidates {
			if ctx.Err() != nil {
				if dialErr == nil {
					dialErr = ctx.Err()
				}
				break
			}
			candCtx := ctx
			var candCancel context.CancelFunc
			if len(candidates) > 1 {
				remainingCandidates := len(candidates) - i
				var perAttempt time.Duration
				if hasDeadline {
					remaining := time.Until(deadline)
					if remaining <= 0 {
						dialErr = context.DeadlineExceeded
						break
					}
					perAttempt = remaining / time.Duration(remainingCandidates)
					if perAttempt < 2*time.Second {
						perAttempt = remaining
						if perAttempt > 2*time.Second {
							perAttempt = 2 * time.Second
						}
					}
				} else {
					perAttempt = 10 * time.Second
				}
				candCtx, candCancel = context.WithTimeout(ctx, perAttempt)
			}
			conn, err := srv.Dial(candCtx, network, candidate)
			if candCancel != nil {
				candCancel()
			}
			if err == nil {
				b.clearDialErrorFor(address)
				return conn, nil
			}
			dialErr = err
			b.appendLog("%s %s failed: %v", label, candidate, err)
		}
		return nil, dialErr
	}
	conn, lastErr := dialCandidates("tailscale dial")
	if conn != nil {
		return conn, nil
	}
	if !b.routeAllApplied.Load() && ctx.Err() == nil {
		if b.tryApplyRouteAll(ctx, srv) {
			retryConn, retryErr := dialCandidates("tailscale dial retry")
			if retryConn != nil {
				return retryConn, nil
			}
			if retryErr != nil {
				lastErr = retryErr
			}
		}
	}
	if lastErr == nil {
		lastErr = errors.New("no candidate addresses available")
	}
	b.recordDialError(address, lastErr)
	return nil, lastErr
}

func interfacesHaveNonLoopbackAddr(ifs []net.Interface) bool {
	for i := range ifs {
		if ifs[i].Flags&net.FlagUp == 0 || ifs[i].Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := ifs[i].Addrs()
		if err != nil {
			continue
		}
		if ifaceAddrsHaveNonLoopbackIP(addrs) {
			return true
		}
	}
	return false
}

func ifaceAddrsHaveNonLoopbackIP(addrs []net.Addr) bool {
	for _, addr := range addrs {
		var ip net.IP
		switch v := addr.(type) {
		case *net.IPNet:
			ip = v.IP
		case *net.IPAddr:
			ip = v.IP
		}
		if ip != nil && !ip.IsLoopback() && !ip.IsUnspecified() {
			return true
		}
	}
	return false
}

func (b *Bridge) handleProbe(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req struct {
		Host string `json:"host"`
		Port int    `json:"port"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	host := strings.TrimSpace(req.Host)
	if host == "" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "host is required"})
		return
	}
	port := req.Port
	if port <= 0 {
		port = 445
	}
	target := joinCleanHostPort(host, port)
	b.mu.RLock()
	peers := b.peers
	b.mu.RUnlock()
	resolvedAddr := b.resolveAddressWithPeers(target, peers)

	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	start := time.Now()
	conn, err := b.DialTailscaleOnly(ctx, "tcp", target)
	latencyMs := time.Since(start).Milliseconds()
	if err != nil {
		writeJSON(w, http.StatusOK, map[string]any{
			"ok":           false,
			"resolvedAddr": resolvedAddr,
			"latencyMs":    latencyMs,
			"error":        err.Error(),
		})
		return
	}
	_ = conn.Close()
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":           true,
		"resolvedAddr": resolvedAddr,
		"latencyMs":    latencyMs,
	})
}

func (b *Bridge) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		host = address
	}

	b.mu.RLock()
	srv := b.tsServer
	connected := b.state == "connected"
	peers := b.peers
	b.mu.RUnlock()

	if srv != nil && b.isTailscaleTarget(host, peers) {
		return b.DialTailscaleOnly(ctx, network, address)
	}

	directDialer := &net.Dialer{Timeout: 10 * time.Second}
	conn, directErr := directDialer.DialContext(ctx, network, address)
	if directErr == nil {
		return conn, nil
	}
	if srv != nil && connected {
		if tsConn, tsErr := b.DialTailscaleOnly(ctx, network, address); tsErr == nil {
			return tsConn, nil
		}
	}
	return nil, directErr
}

func normalizeTailscalePeerName(name string) string {
	s := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(strings.Trim(name, "[]"))), ".")
	s = strings.TrimSuffix(s, ".local")
	s = strings.TrimSuffix(s, ".")
	if s == "" {
		return ""
	}
	var out strings.Builder
	prevSep := false
	for _, r := range s {
		if r == ' ' || r == '\t' || r == '_' || r == '-' {
			if out.Len() > 0 && !prevSep {
				out.WriteByte('-')
				prevSep = true
			}
		} else {
			out.WriteRune(r)
			prevSep = false
		}
	}
	return strings.Trim(out.String(), "-")
}

func matchesPeerName(p PeerInfo, trimmed string) bool {
	if trimmed == "" {
		return false
	}
	peerDNS := strings.TrimSuffix(strings.TrimSpace(p.DNSName), ".")
	peerShortDNS := peerDNS
	if dot := strings.IndexByte(peerDNS, '.'); dot >= 0 {
		peerShortDNS = peerDNS[:dot]
	}
	if strings.EqualFold(p.TailscaleIP, trimmed) ||
		strings.EqualFold(p.HostName, trimmed) ||
		(peerDNS != "" && strings.EqualFold(peerDNS, trimmed)) ||
		(peerShortDNS != "" && strings.EqualFold(peerShortDNS, trimmed)) {
		return true
	}
	if _, err := netip.ParseAddr(trimmed); err == nil {
		return false
	}
	normHost := normalizeTailscalePeerName(trimmed)
	if normHost == "" {
		return false
	}
	normPeerHost := normalizeTailscalePeerName(p.HostName)
	normPeerShortDNS := normalizeTailscalePeerName(peerShortDNS)
	return (normPeerHost != "" && normPeerHost == normHost) ||
		(normPeerShortDNS != "" && normPeerShortDNS == normHost)
}

func resolveTailscalePeerIP(host string, peers []PeerInfo) string {
	trimmed := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(strings.Trim(host, "[]"))), ".")
	if trimmed == "" {
		return ""
	}
	if _, err := netip.ParseAddr(trimmed); err == nil {
		return ""
	}
	var fallback string
	for _, p := range peers {
		ip := strings.TrimSpace(p.TailscaleIP)
		if ip == "" || !matchesPeerName(p, trimmed) {
			continue
		}
		if p.Online {
			return ip
		}
		if fallback == "" {
			fallback = ip
		}
	}
	return fallback
}

func (b *Bridge) resolveAddressWithPeers(address string, peers []PeerInfo) string {
	host, port, err := net.SplitHostPort(address)
	if err != nil {
		return address
	}
	if ip := resolveTailscalePeerIP(host, peers); ip != "" {
		return net.JoinHostPort(strings.Trim(strings.TrimSpace(ip), "[]"), port)
	}
	return address
}

func (b *Bridge) isTailscaleTarget(host string, peers []PeerInfo) bool {
	trimmed := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(strings.Trim(host, "[]"))), ".")
	if trimmed == "" {
		return false
	}
	if strings.HasSuffix(trimmed, ".ts.net") {
		return true
	}
	parsedAddr, addrErr := netip.ParseAddr(trimmed)
	if addrErr == nil {
		tsV4Range := netip.MustParsePrefix("100.64.0.0/10")
		tsV6Range := netip.MustParsePrefix("fd7a:115c:a1e0::/48")
		if tsV4Range.Contains(parsedAddr) || tsV6Range.Contains(parsedAddr) {
			return true
		}
	}
	for _, p := range peers {
		if matchesPeerName(p, trimmed) {
			return true
		}
		if addrErr == nil {
			for _, route := range p.Routes {
				if pfx, err := netip.ParsePrefix(strings.TrimSpace(route)); err == nil && pfx.Bits() > 0 && pfx.Contains(parsedAddr) {
					return true
				}
			}
		}
	}
	return false
}

func (b *Bridge) withRecovery(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if rec := recover(); rec != nil {
				stack := string(debug.Stack())
				b.appendLog("http panic on %s %s: %v\n%s", r.Method, r.URL.Path, rec, stack)
				writeJSON(w, http.StatusInternalServerError, map[string]string{
					"error": fmt.Sprintf("bridge panic: %v", rec),
				})
			}
		}()
		next.ServeHTTP(w, r)
	})
}

func (b *Bridge) requireAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		provided := r.Header.Get("X-Nuvio-Bridge-Token")
		if len(provided) != len(b.token) ||
			subtle.ConstantTimeCompare([]byte(provided), []byte(b.token)) != 1 {
			writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "unauthorized"})
			return
		}
		next(w, r)
	}
}

func (b *Bridge) handleStatus(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	writeJSON(w, http.StatusOK, b.Snapshot())
}

type startRequest struct {
	StateDir string `json:"stateDir"`
	Hostname string `json:"hostname"`
	AuthKey  string `json:"authKey,omitempty"`
}

func (b *Bridge) handleStart(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	var req startRequest
	_ = json.NewDecoder(r.Body).Decode(&req)
	if err := b.StartTailscale(req.StateDir, req.Hostname, req.AuthKey); err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
		return
	}
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func (b *Bridge) handleStop(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	_ = b.StopTailscale()
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func (b *Bridge) handleLogout(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	_ = b.LogoutTailscale(r.Context())
	writeJSON(w, http.StatusOK, b.Snapshot())
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func sanitizeHostname(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		if sys, err := os.Hostname(); err == nil && sys != "" {
			trimmed = "nuvio-" + sys
		} else {
			trimmed = "nuvio-device"
		}
	}
	var out strings.Builder
	for _, r := range strings.ToLower(trimmed) {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-':
			out.WriteRune(r)
		case r == ' ' || r == '_' || r == '.':
			out.WriteRune('-')
		}
	}
	cleaned := strings.Trim(out.String(), "-")
	if cleaned == "" {
		return "nuvio-device"
	}
	if len(cleaned) > 63 {
		cleaned = strings.TrimRight(cleaned[:63], "-")
	}
	return cleaned
}

func formatHostPort(host string, port int) string {
	return joinCleanHostPort(host, port)
}
