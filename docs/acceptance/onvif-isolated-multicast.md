# Isolated ONVIF link-local multicast proof

The paired grouped transport on the pinned Onvif-Proxy b204db9 is intentionally
literal loopback/unicast and cannot claim multicast. The same pinned SDK also
provides standalone device mode: explicit private NIC, TTL 1, UDP membership
in 239.255.255.250:3702, and independent client multicast Probe. This fixture
enables that standalone option only for **one** authenticated synthetic camera
inside the fixed Linux internal Docker bridge. Nothing changes in the stock
0.1.2 build, default paired loopback mode, or capacity topology.

The fixture refuses non-fixture namespace/capacity, missing authentication,
arbitrary bind/RTSP addresses, extra active interfaces, a default IPv4 route,
any route beyond its attached private subnet, and non-link-local IPv6. It accepts only the fixed app and independent-client
addresses on 172.28.197.0/28 for their respective roles. Compose declares one
internal IPv4-only bridge, drops all capabilities, and never publishes ports.
The bridge uses Docker Engine 28+ isolated gateway mode, with no IPv4 address
on the host bridge; CI independently checks that address is absent. The app
console is used only by an exec inside the app container. The probe
runs in a **separate container** with its own bridge IP and never calls
targeted unicast.

Run with Linux Docker Engine 28+, BuildKit and Compose v2:

    bash scripts/run-onvif-isolated-multicast-proof.sh

The launcher generates an ephemeral synthetic fixture password and passes
only a private-mounted file to the containers. It cold-builds the
source-pinned paired proof image described in
[the separate paired build](../onvif-paired-compose.md). The audit requires an
actual kernel multicast membership in the app, a real independent SDK
multicast Probe/ProbeMatch with exact XAddr/EPR and authenticated SOAP serial,
no ProbeMatch and a closed SOAP port after destroy, then the same identity
on a second app run. When tcpdump is available, the launcher also prints UDP
headers from only the app's fixture veth. No live media, archive source, or
codec is configured.

This is one-device link-local discovery and cleanup on a private Docker
bridge, not a production/LAN/VLAN or macOS claim, hardware/certification
evidence, multicast scalability, or a claim that the grouped path supports
multicast. There is no host/LAN multicast traffic or external target selection.
