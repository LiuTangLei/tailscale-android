// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.tailscale.ipn.util.TSLog
import java.net.Inet4Address
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import libtailscale.Libtailscale

/** The effective path can change while resolvers stay identical. */
internal data class NetworkPath(
    val networkHandle: Long? = null,
    val interfaceName: String? = null,
    val addresses: Set<String> = emptySet(),
    val gateway: String? = null,
) {
  fun publishIfChanged(
      previous: NetworkPath,
      dnsChanged: Boolean,
      notify: (gateway: String, iface: String) -> Unit,
  ) {
    if (this != previous || dnsChanged) notify(gateway.orEmpty(), interfaceName.orEmpty())
  }
}

internal data class NetworkCandidate<T>(
    val value: T,
    val internet: Boolean,
    val notVpn: Boolean,
    val validated: Boolean,
    val hasDns: Boolean,
    val nonMetered: Boolean,
)

internal fun <T> pickPreferredNetwork(candidates: List<NetworkCandidate<T>>): T? {
  fun pick(requireValidated: Boolean, requireDNS: Boolean): T? {
    val matching = candidates.filter {
      it.internet && it.notVpn && (!requireValidated || it.validated) && (!requireDNS || it.hasDns)
    }

    return matching.firstOrNull { it.nonMetered }?.value ?: matching.firstOrNull()?.value
  }

  return pick(requireValidated = true, requireDNS = true)
      ?: pick(requireValidated = true, requireDNS = false)
      ?: pick(requireValidated = false, requireDNS = true)
      ?: pick(requireValidated = false, requireDNS = false)
}

object NetworkChangeCallback {

  private const val TAG = "NetworkChangeCallback"

  private data class NetworkInfo(var caps: NetworkCapabilities, var linkProps: LinkProperties)

  private val lock = ReentrantLock()

  // All currently active non-VPN networks we know about.
  private val activeNetworks = mutableMapOf<Network, NetworkInfo>()

  // Cached chosen default network for outbound sockets.
  @Volatile
  var cachedDefaultNetwork: Network? = null
    private set

  // Convenience: cached interface name for logging.
  @Volatile
  var cachedDefaultInterfaceName: String? = null
    private set

  // The last effective path we notified the core about. Guarded by [lock].
  private var lastNetworkPath = NetworkPath()

  @Volatile private var underlyingNetworkListener: ((Network?) -> Unit)? = null

  fun setUnderlyingNetworkListener(listener: ((Network?) -> Unit)?) {
    underlyingNetworkListener = listener
  }

  // monitorDnsChanges sets up a network callback to monitor changes to the
  // system's network state and update the DNS configuration when interfaces
  // become available or properties of those interfaces change.
  fun monitorDnsChanges(connectivityManager: ConnectivityManager, dns: DnsConfig) {
    val networkConnectivityRequest =
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

    // Use registerNetworkCallback to listen for updates from all networks, and
    // then update DNS configs for the best network when LinkProperties are changed.
    // Per
    // https://developer.android.com/reference/android/net/ConnectivityManager.NetworkCallback#onAvailable(android.net.Network), this happens after all other updates.
    //
    // Note that we can't use registerDefaultNetworkCallback because the
    // default network used by Tailscale will always show up with capability
    // NOT_VPN=false, and we must filter out NOT_VPN networks to avoid routing
    // loops.
    connectivityManager.registerNetworkCallback(
        networkConnectivityRequest,
        object : ConnectivityManager.NetworkCallback() {

          override fun onAvailable(network: Network) {
            super.onAvailable(network)

            TSLog.d(TAG, "onAvailable: network $network")

            lock.withLock {
              activeNetworks[network] = NetworkInfo(NetworkCapabilities(), LinkProperties())
              updateNetworkStateLocked("onAvailable", dns)
            }
          }

          override fun onCapabilitiesChanged(
              network: Network,
              capabilities: NetworkCapabilities,
          ) {
            super.onCapabilitiesChanged(network, capabilities)

            lock.withLock {
              activeNetworks[network]?.caps = capabilities
              updateNetworkStateLocked("onCapabilitiesChanged", dns)
            }
          }

          override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            super.onLinkPropertiesChanged(network, linkProperties)

            lock.withLock {
              activeNetworks[network]?.linkProps = linkProperties
              updateNetworkStateLocked("onLinkPropertiesChanged", dns)
            }
          }

          override fun onLost(network: Network) {
            super.onLost(network)

            TSLog.d(TAG, "onLost: network $network")

            lock.withLock {
              activeNetworks.remove(network)
              updateNetworkStateLocked("onLost", dns)
            }
          }
        },
    )
  }

  // pickDefaultNetwork returns a non-VPN network to use as the 'default'
  // network; one that is used as a gateway to the internet and from which we
  // obtain our DNS servers.
  //
  // Networks are preferred in this order:
  //   1. VALIDATED + INTERNET + NOT_VPN + DNS
  //   2. VALIDATED + INTERNET + NOT_VPN
  //   3. INTERNET + NOT_VPN + DNS
  //   4. INTERNET + NOT_VPN
  //   5. null
  //
  // Within each group, prefer a non-metered network. VALIDATED is preferred,
  // but not required, because per
  // https://developer.android.com/develop/connectivity/network-ops/reading-network-state,
  // newly available networks may be usable before Android has finished validating them.
  private fun pickDefaultNetwork(): Network? {
    return pickPreferredNetwork(
        activeNetworks.map { (network, info) ->
          NetworkCandidate(
              value = network,
              internet = info.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
              notVpn = info.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
              validated = info.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
              hasDns = info.linkProps.dnsServers.isNotEmpty(),
              nonMetered = info.caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
          )
        }
    )
  }

  private fun defaultGateway(info: NetworkInfo): String? {
    return info.linkProps.routes
        .filter { it.isDefaultRoute && it.gateway != null }
        .sortedBy { if (it.gateway is Inet4Address) 0 else 1 }
        .firstNotNullOfOrNull { it.gateway?.hostAddress }
  }

  private fun dnsConfigString(info: NetworkInfo): String {
    val sb = StringBuilder()
    for (ip in info.linkProps.dnsServers) {
      sb.append(ip.hostAddress).append(" ")
    }

    val searchDomains: String? = info.linkProps.domains
    if (searchDomains != null) {
      sb.append("\n")
      sb.append(searchDomains)
    }
    return sb.toString()
  }

  private fun updateNetworkStateLocked(why: String, dns: DnsConfig) {
    val previous = lastNetworkPath
    val network = pickDefaultNetwork()
    val info = activeNetworks[network]
    val path =
        NetworkPath(
            networkHandle = network?.networkHandle,
            interfaceName = info?.linkProps?.interfaceName,
            addresses = info?.linkProps?.linkAddresses?.map { it.toString() }?.toSet().orEmpty(),
            gateway = info?.let(::defaultGateway),
        )
    cachedDefaultNetwork = network
    cachedDefaultInterfaceName = path.interfaceName
    lastNetworkPath = path

    if (path.networkHandle != previous.networkHandle) underlyingNetworkListener?.invoke(network)

    val dnsChanged = dns.updateDNSFromNetwork(info?.let(::dnsConfigString).orEmpty())
    path.publishIfChanged(previous, dnsChanged) { gateway, iface ->
      TSLog.d(TAG, "$why: network=$network iface=$iface dnsChanged=$dnsChanged")
      Libtailscale.onGatewayChanged(gateway)
      Libtailscale.onDNSConfigChanged(iface)
    }
  }
}
