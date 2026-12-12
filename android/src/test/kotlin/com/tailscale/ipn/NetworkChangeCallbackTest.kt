// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkChangeCallbackTest {
  @Test
  fun prefersValidatedNetworkWithDns() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("unvalidated-dns", validated = false, hasDns = true),
                candidate("validated-no-dns", validated = true, hasDns = false),
                candidate("validated-dns", validated = true, hasDns = true),
            )
        )

    assertEquals("validated-dns", result)
  }

  @Test
  fun prefersValidatedNetworkWithoutDnsOverUnvalidatedNetworkWithDns() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("unvalidated-dns", validated = false, hasDns = true),
                candidate("validated-no-dns", validated = true, hasDns = false),
            )
        )

    assertEquals("validated-no-dns", result)
  }

  @Test
  fun fallsBackToUnvalidatedNetworkWithDns() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("unvalidated-no-dns", validated = false, hasDns = false),
                candidate("unvalidated-dns", validated = false, hasDns = true),
            )
        )

    assertEquals("unvalidated-dns", result)
  }

  @Test
  fun fallsBackToUnvalidatedNetworkWithoutDns() {
    val result =
        pickPreferredNetwork(listOf(candidate("unvalidated", validated = false, hasDns = false)))

    assertEquals("unvalidated", result)
  }

  @Test
  fun prefersNonMeteredNetworkWithinSameTier() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("metered", nonMetered = false),
                candidate("non-metered", nonMetered = true),
            )
        )

    assertEquals("non-metered", result)
  }

  @Test
  fun ignoresNetworksWithoutInternet() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("no-internet", internet = false),
                candidate("internet"),
            )
        )

    assertEquals("internet", result)
  }

  @Test
  fun ignoresVpnNetworks() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("vpn", notVpn = false),
                candidate("non-vpn"),
            )
        )

    assertEquals("non-vpn", result)
  }

  @Test
  fun returnsNullWhenNoUsableNetworkExists() {
    val result =
        pickPreferredNetwork(
            listOf(
                candidate("no-internet", internet = false),
                candidate("vpn", notVpn = false),
            )
        )

    assertNull(result)
  }

  @Test
  fun networkCanBecomePreferredWhenItBecomesValidated() {
    val cellular = candidate("cellular", validated = true, nonMetered = false)
    val wifi = candidate("wifi", validated = false, nonMetered = true)

    assertEquals("cellular", pickPreferredNetwork(listOf(cellular, wifi)))

    val validatedWifi = wifi.copy(validated = true)

    assertEquals("wifi", pickPreferredNetwork(listOf(cellular, validatedWifi)))
  }

  @Test
  fun sameResolversStillPublishHandoffsAndClearOfflineState() {
    val dns = DnsConfig()
    val observed = mutableListOf<Pair<String, String>>()
    var previous = NetworkPath()
    fun publish(path: NetworkPath, resolvers: String = "192.0.2.53") {
      val dnsChanged = dns.updateDNSFromNetwork(resolvers)
      path.publishIfChanged(previous, dnsChanged) { gateway, iface ->
        observed.add(gateway to iface)
      }
      previous = path
    }
    val wifi = NetworkPath(1L, "wlan0", setOf("192.0.2.2/24"), "192.0.2.1")
    publish(wifi)
    publish(wifi.copy())
    publish(NetworkPath(2L, "rmnet0", setOf("192.0.2.3/24"), "192.0.2.254"))
    publish(NetworkPath(), "")
    assertEquals("", dns.dnsConfigAsString)
    publish(wifi.copy(networkHandle = 3L, interfaceName = "wlan1"))
    assertEquals(
        listOf("192.0.2.1" to "wlan0", "192.0.2.254" to "rmnet0", "" to "", "192.0.2.1" to "wlan1"),
        observed,
    )
    assertEquals("192.0.2.53", dns.dnsConfigAsString)
  }

  @Test
  fun individualPathAndDnsChangesWakeTheCore() {
    val path = NetworkPath(1L, "wlan0", setOf("192.0.2.1/24", "2001:db8::1/64"), "192.0.2.254")
    var calls = 0
    for (next in
        listOf(
            path.copy(networkHandle = 2L),
            path.copy(interfaceName = "wlan1"),
            path.copy(addresses = setOf("192.0.2.3/24")),
            path.copy(gateway = "192.0.2.250"),
            path.copy(addresses = path.addresses.reversed().toSet()),
        )) {
      next.publishIfChanged(path, false) { _, _ -> calls++ }
    }
    assertEquals(4, calls)
    path.publishIfChanged(path, true) { _, _ -> calls++ }
    assertEquals(5, calls)
  }

  private fun candidate(
      name: String,
      internet: Boolean = true,
      notVpn: Boolean = true,
      validated: Boolean = true,
      hasDns: Boolean = true,
      nonMetered: Boolean = false,
  ) =
      NetworkCandidate(
          value = name,
          internet = internet,
          notVpn = notVpn,
          validated = validated,
          hasDns = hasDns,
          nonMetered = nonMetered,
      )
}
