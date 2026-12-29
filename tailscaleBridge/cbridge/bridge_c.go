package main

/*
#include <stdlib.h>
*/
import "C"

import (
	"fmt"
	"sync"
	"unsafe"

	tsbridge "github.com/pierino971/NuvioTV-SMB/tailscaleBridge"
)

var (
	cBridgeMu sync.Mutex
	cBridge   *tsbridge.Bridge
)

func main() {}

func startBridgeGo(stateDir string) (res string, err error) {
	defer func() {
		if r := recover(); r != nil {
			res = ""
			err = fmt.Errorf("bridge start panic: %v", r)
		}
	}()
	cBridgeMu.Lock()
	defer cBridgeMu.Unlock()

	if cBridge == nil {
		bridge, startErr := tsbridge.StartBridge(stateDir)
		if startErr != nil {
			return "", startErr
		}
		cBridge = bridge
	}
	return fmt.Sprintf("%d|%d|%s", cBridge.ControlPort(), cBridge.SocksPort(), cBridge.Token()), nil
}

func stopBridgeGo() {
	defer func() {
		_ = recover()
	}()
	cBridgeMu.Lock()
	bridge := cBridge
	cBridge = nil
	cBridgeMu.Unlock()
	if bridge != nil {
		_ = bridge.Close()
	}
}

//export nuvio_tsbridge_start
func nuvio_tsbridge_start(stateDir *C.char) *C.char {
	dir := ""
	if stateDir != nil {
		dir = C.GoString(stateDir)
	}
	result, err := startBridgeGo(dir)
	if err != nil {
		return C.CString("ERR|" + err.Error())
	}
	return C.CString(result)
}

//export nuvio_tsbridge_stop
func nuvio_tsbridge_stop() {
	stopBridgeGo()
}

//export nuvio_tsbridge_free_string
func nuvio_tsbridge_free_string(str *C.char) {
	if str != nil {
		C.free(unsafe.Pointer(str))
	}
}
