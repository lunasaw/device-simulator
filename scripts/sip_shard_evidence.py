"""Independent per-shard proof; never infer a checksum from simulator-side counts."""
import hashlib
from concurrent.futures import ThreadPoolExecutor

COUNTS = ("online", "activeRegistrations", "registeredUnique", "heartbeatUnique",
          "heartbeatAccepted", "registerAccepted", "unregisterAccepted", "unregisteredUnique",
          "expired", "challenges", "authFailures")

def plan(count, shards, omitted=()):
    if not 1 <= shards <= 8 or count < shards:
        raise ValueError("one to eight nonempty peers required")
    include = set(range(1,count+1))
    omitted = set(omitted)
    if not omitted.issubset(include):
        raise ValueError("selected device outside the run")
    result = []
    for index in range(shards):
        suffixes = [n for n in range(1, count + 1) if n % shards == index and n not in omitted]
        ids = "".join(f"3402000000132{n:07d}\n" for n in suffixes)
        result.append((len(suffixes), hashlib.sha256(ids.encode()).hexdigest()))
    return result

def aggregate(fetch, ports):
    if len(set(ports)) != len(ports):
        raise ValueError("duplicate evidence port")
    with ThreadPoolExecutor(max_workers=len(ports)) as pool:
        shards = list(pool.map(fetch, ports))
    totals = {k: sum(int(peer[k]) for peer in shards) for k in COUNTS}
    totals["shards"] = shards
    return totals

def assert_exact(checks, aggregate):
    peers = aggregate["shards"]
    assert len(checks) == len(peers), "missing peer"
    for i, ((count, digest), peer) in enumerate(zip(checks, peers)):
        assert peer["online"] == peer["activeRegistrations"] == count, (i, count, peer)
        assert peer["onlineIdsSha256"] == digest, (i, "wrong identity set")
