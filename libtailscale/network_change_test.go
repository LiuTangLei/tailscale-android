// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import "testing"

func TestPendingNetworkChangeAlwaysKeepsLatest(t *testing.T) {
	for _, changes := range [][]string{{"wlan0", "rmnet0", ""}, {"wlan0", "rmnet0", "", "wlan1"}} {
		for _, ifname := range changes {
			OnDNSConfigChanged(ifname)
		}
		select {
		case got := <-onDNSConfigChanged:
			if want := changes[len(changes)-1]; got != want {
				t.Fatalf("got %q, want latest interface %q", got, want)
			}
		default:
			t.Fatal("missing network change")
		}
	}
}
