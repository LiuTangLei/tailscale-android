// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "sync"

var (
	onDNSConfigChanged = make(chan string, 1)
	networkChangeMu    sync.Mutex
)

// OnDNSConfigChanged replaces the pending interface name, including an empty
// name when offline. A slow backend must still observe the most recent route.
func OnDNSConfigChanged(ifname string) {
	networkChangeMu.Lock()
	defer networkChangeMu.Unlock()
	select {
	case <-onDNSConfigChanged:
	default:
	}
	onDNSConfigChanged <- ifname
}
