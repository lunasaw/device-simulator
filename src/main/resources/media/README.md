# Embedded ZLMediaKit (`media/`) Resources

This directory holds platform-specific `MediaServer` binaries and the shared `config.ini` template used by `EmbeddedZlmServer`.

## Platform Directory Layout

`EmbeddedZlmServer` detects the current operating system (`os.name`) and CPU architecture (`os.arch`), then resolves the binary in this order:

| Platform | Classpath Resource |
| --- | --- |
| macOS Apple Silicon (`arm64`/`aarch64`) | `media/darwin-aarch64/MediaServer` |
| macOS Intel (`x86_64`/`amd64`) | `media/darwin-amd64/MediaServer` (fallback: `media/darwin-x86_64/MediaServer`) |
| Linux x86_64 (`amd64`/`x86_64`) | `media/linux-amd64/MediaServer` |
| Linux ARM64 (`aarch64`/`arm64`) | `media/linux-aarch64/MediaServer` |
| Windows x64 (`amd64`/`x86_64`) | `media/windows-amd64/MediaServer.exe` |

A platform-specific `media/<os>-<arch>/config.ini` overrides the shared `media/config.ini` when present.

## Security & Runtime Behavior

- `config.ini` in this directory is a sanitized template with empty `api.secret`, hooks disabled, and privileged ports disabled (`0`).
- At runtime, `EmbeddedZlmServer` extracts the binary and writes an ephemeral `0600` config file inside the instance working directory with a per-run random `api.secret` and allocated loopback ports.
- To add support for another OS/architecture, drop its self-contained `MediaServer` binary into the matching directory above.
