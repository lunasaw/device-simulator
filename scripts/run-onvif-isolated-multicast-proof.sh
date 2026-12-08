#!/usr/bin/env bash
set -euo pipefail
if [[ "$(uname -s)" != Linux ]]; then
  echo "Run only on an isolated Linux Docker host" >&2
  exit 2
fi
cd -- "$(dirname -- "$0")/.."
engine=$(docker version --format '{{.Server.Version}}')
major=${engine%%.*}
[[ "$major" =~ ^[0-9]+$ && "$major" -ge 28 ]] || { echo "Docker Engine 28+ isolated bridge required" >&2; exit 2; }
scratch=$(mktemp -d)
trace_pid=
flush_trace() {
  if [[ -n "$trace_pid" ]]; then
    sudo -n kill -INT "$trace_pid" 2>/dev/null || true
    wait "$trace_pid" 2>/dev/null || true
    trace_pid=
    cat "$scratch/udp-trace"
  fi
}
chmod 0700 "$scratch"
export DS_ONVIF_MULTICAST_SECRET_FILE="$scratch/secret"
openssl rand -hex 24 > "$DS_ONVIF_MULTICAST_SECRET_FILE"
chmod 0444 "$DS_ONVIF_MULTICAST_SECRET_FILE"
compose=(docker compose -f compose.onvif-multicast.yaml -p onvif-multicast-proof --profile proof)
cleanup() {
  rc=$?
  flush_trace
  if ((rc)); then "${compose[@]}" logs --no-color >&2 || true; fi
  "${compose[@]}" down -v --remove-orphans
  rm -rf -- "$scratch"
}
trap cleanup EXIT
"${compose[@]}" config --format json >"$scratch/config.json"
python3 - "$scratch/config.json" <<'PY'
import json, sys
with open(sys.argv[1]) as src:
    cfg = json.load(src)
assert set(cfg["services"]) == {"simulator", "client"}
assert set(cfg["networks"]) == {"multicast-lab"}
assert cfg["networks"]["multicast-lab"]["internal"] is True
assert not cfg["networks"]["multicast-lab"].get("enable_ipv6")
assert cfg["networks"]["multicast-lab"]["driver_opts"]["com.docker.network.bridge.gateway_mode_ipv4"] == "isolated"
for service, endpoint in (("simulator", "172.28.197.2"), ("client", "172.28.197.3")):
    c = cfg["services"][service]
    assert not c.get("ports") and not c.get("network_mode") and not c.get("privileged")
    assert c["networks"] == {"multicast-lab": {"ipv4_address": endpoint}}
    assert c["read_only"] is True and c["cap_drop"] == ["ALL"]
PY
"${compose[@]}" build --pull --no-cache simulator
docker image inspect device-simulator-onvif-multicast-proof:local --format 'ONVIF_MULTICAST_IMAGE={{.Id}}'
"${compose[@]}" up --no-build -d simulator client
app=$("${compose[@]}" ps -q simulator)
client=$("${compose[@]}" ps -q client)
[[ -n "$app" && -n "$client" && "$app" != "$client" ]]
bridge=$(docker inspect --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$app")
test "$(docker inspect --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$client")" = "$bridge"
test "$(docker network inspect --format '{{.Internal}} {{.EnableIPv6}} {{.Driver}}' "$bridge")" = "true false bridge"
test "$(docker network inspect --format '{{index .Options "com.docker.network.bridge.gateway_mode_ipv4"}}' "$bridge")" = isolated
bridge_id=$(docker network inspect --format '{{.Id}}' "$bridge")
bridge_device="br-${bridge_id:0:12}"
ip link show dev "$bridge_device" >/dev/null
test -z "$(ip -o -4 addr show dev "$bridge_device")"
for container in "$app" "$client"; do
  ports=$(docker inspect --format '{{json .HostConfig.PortBindings}}' "$container")
  [[ "$ports" == "null" || "$ports" == "{}" ]]
done
echo "ONVIF_MULTICAST_TOPOLOGY bridge=internal gatewayMode=isolated hostBridgeIPv4=none ipv6=false publishedPorts=0 appAndClient=separate"
# Observe UDP headers on the app's one fixture veth, never on a host/external interface.
if command -v tcpdump >/dev/null 2>&1; then
  link_index=$(docker exec "$app" cat /sys/class/net/eth0/iflink)
  app_veth=$(ip -o link show | awk -F': ' -v idx="$link_index" '$1 == idx {sub(/@.*/, "", $2); print $2}')
  [[ "$app_veth" == veth* ]]
  sudo -n timeout -s INT 40 tcpdump -i "$app_veth" -p -n -l -q 'udp port 3702' >"$scratch/udp-trace" 2>&1 &
  trace_pid=$!
  sleep .3
fi
proof=io.github.lunasaw.devicesimulator.onvif.PairedOnvifMulticastProbe
probe_cp='/proof:/app/classes:/app/lib/*'
for round in 1 2; do
  "${compose[@]}" exec -T simulator java -cp "$probe_cp" "$proof" operator-start
  "${compose[@]}" exec -T client java -cp "$probe_cp" "$proof" client-probe | tee "$scratch/round-$round.log"
  "${compose[@]}" exec -T simulator java -cp "$probe_cp" "$proof" operator-stop
  "${compose[@]}" exec -T client java -cp "$probe_cp" "$proof" client-absent
done
cmp "$scratch/round-1.log" "$scratch/round-2.log"
flush_trace
"${compose[@]}" down -v --remove-orphans
test -z "$("${compose[@]}" ps -a -q)"
if docker network inspect "$bridge" >/dev/null 2>&1; then
  echo "isolated bridge remained after cleanup" >&2
  exit 1
fi
trap - EXIT
rm -rf -- "$scratch"
echo "ONVIF_MULTICAST_INTERNAL_COMPOSE_PASS cameras=1 repeats=2 stableEpr=true removed=true"
