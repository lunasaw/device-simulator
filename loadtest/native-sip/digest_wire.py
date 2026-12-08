"""SIP Digest headers and framed parser for the local simulated fixture."""
import hashlib, re, secrets

HOST = "127.0.0.1"
PLATFORM = "34020000002000000001"

def parse(wire):
    start, _, body = wire.decode("utf-8").partition("\r\n\r\n")
    first, *fields = start.split("\r\n")
    return first, {k.lower(): v.strip() for k, v in
                   (line.split(":", 1) for line in fields if ":" in line)}, body

def digest(header, username, password, uri):
    if not header.lower().startswith("digest "):
        raise ValueError("expected_digest_challenge")
    vals = {m[0].lower(): m[1] if m[1] else m[2] for m in
            re.findall(r'([a-zA-Z0-9_-]+)\s*=\s*(?:"([^"]*)"|([^,\s]+))', header)}
    algorithm = vals.get("algorithm", "MD5").upper()
    fn = {"MD5": hashlib.md5, "SHA-256": hashlib.sha256}.get(algorithm)
    if not fn or "realm" not in vals or "nonce" not in vals:
        raise ValueError("unsupported_fixture_digest")
    def h(v):
        return fn(v.encode("utf-8")).hexdigest()
    realm, nonce = vals["realm"], vals["nonce"]
    ha1, ha2 = h(f"{username}:{realm}:{password}"), h(f"REGISTER:{uri}")
    qop = vals.get("qop", "")
    options = []
    if qop:
        if "auth" not in [x.strip() for x in qop.split(",")]:
            raise ValueError("unsupported_fixture_qop")
        cn, nc = secrets.token_hex(8), "00000001"
        result = h(f"{ha1}:{nonce}:{nc}:{cn}:auth:{ha2}")
        options += ["qop=auth", f'nc={nc}', f'cnonce="{cn}"']
    else:
        result = h(f"{ha1}:{nonce}:{ha2}")
    items = [f'username="{username}"', f'realm="{realm}"', f'nonce="{nonce}"',
             f'uri="{uri}"', f'response="{result}"', f'algorithm={algorithm}'] + options
    if "opaque" in vals:
        items.append(f'opaque="{vals["opaque"]}"')
    return "Digest " + ", ".join(items)
