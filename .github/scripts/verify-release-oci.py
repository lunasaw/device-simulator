"""Read a Buildx OCI archive without extracting it; verify descriptors/content."""
import hashlib
import json
import re
import sys
import tarfile


def verify(path, architecture):
    with tarfile.open(path, "r:*") as archive:
        def read_json(name):
            with archive.extractfile(name) as stream:
                return json.load(stream)

        def blob(desc, *, read=False):
            algorithm, digest = desc["digest"].split(":", 1)
            if algorithm != "sha256" or not re.fullmatch(r"[0-9a-f]{64}", digest):
                raise ValueError(f"unsupported digest {desc['digest']}")
            member = archive.getmember(f"blobs/sha256/{digest}")
            if not member.isfile() or member.size != desc["size"]:
                raise ValueError(f"invalid blob member for {desc['digest']}")
            with archive.extractfile(member) as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                    raise ValueError(f"bad blob digest {desc['digest']}")
                if read:
                    stream.seek(0)
                    return json.load(stream)

        index = read_json("index.json")
        if len(index["manifests"]) != 1:
            raise ValueError("one image manifest required; attestation is not a runnable image")
        manifest_ref, = index["manifests"]
        manifest = blob(manifest_ref, read=True)
        config = blob(manifest["config"], read=True)
        if not manifest["layers"] or len(manifest["layers"]) != len(config["rootfs"]["diff_ids"]):
            raise ValueError("empty or inconsistent layer list")
        for layer in manifest["layers"]:
            blob(layer)
        platform = (config["os"], config["architecture"])
        if platform != ("linux", architecture):
            raise ValueError(f"unexpected platform {platform}")
        if config["config"]["Cmd"] != ["io.github.lunasaw.devicesimulator.web.PairedMain"]:
            raise ValueError("unexpected runtime entry point")
        if config["config"]["User"] != "10001:10001":
            raise ValueError("candidate must run as unprivileged uid/gid 10001")
        return {
            "platform": "/".join(platform),
            "imageManifest": manifest_ref,
            "imageConfigDigest": manifest["config"]["digest"],
            "layerDigests": [layer["digest"] for layer in manifest["layers"]],
            "uncompressedLayerDigests": config["rootfs"]["diff_ids"],
        }


if __name__ == "__main__":
    print(json.dumps(verify(sys.argv[1], sys.argv[2]), indent=2))
