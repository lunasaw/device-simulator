# Released Sip-Proxy 1.8.10: native GB client baseline

**Blocked before scale:** correct per-device authenticated REGISTER did not
pass the one- or two-device precheck. This probes released GB signaling
only, not the simulator's separate UDP flow, not media, not ONVIF, and
not a production or performance-capacity result.

## Exact test route

- Stock `@EnableSipClient`, `SipLayer` loopback provider,
  `ClientCommandSender.sendRegisterCommand/sendUnregisterCommand`,
  `CustomerSipListener`, and `ClientRegisterResponseProcessor`.
  The probe checks the runtime code sources are the released
  `gb28181-client-1.8.10.jar` and `sip-common-1.8.10.jar`. It uses no
  replacement client transport, response processing, or transaction routing.
- One fixed application-side `ClientDeviceSupplier` provides fixture A and
  the platform record; it is selected as Spring's primary documented
  extension alongside the auto-discovered SDK default. Two intended
  devices A and B use a single SDK provider; there is no global identity
  mutation between sends, no reflection, and no custom per-transaction
  context workaround.
- An independent JVM runs an ordinary JAIN SIP registrar with actual SIP
  server transactions, separate synthetic A/B credentials, normal MD5
  `WWW-Authenticate`, and strict Digest/source/nonce/identity checks. It
  always targets loopback. No redirects or malformed requests are sent;
  traffic is confined to that socket pair.
- For diagnosis only the **stateful-first** control uses the released
  `SipRequestBuilderFactory` and `SipMessageTransmitter.transmitStateful`
  to send the initial request; the stock dispatcher and REGISTER response
  processor handle the challenge and retry unchanged. It is not a substitute
  for the documented client command path.
- Time sync is disabled in this fixed loopback fixture. Results from
  actual wire events and Spring SDK events are separate.

Cache provenance for the exact Maven Central artifacts under test
(SHA-256):
- `gb28181-client-1.8.10.jar`: `9ac1dd5e00594412700ddb50334f56f0307aabd2cdc2483db6295b572cf56ce8`
- `sip-common-1.8.10.jar`: `ebfd347162049dbcc1e26cf3fe13a2feccae7f74eb4161dd86672e61e020cd91`

## Observed 1.8.10 results

Six bounded cases, 8 total logical REGISTER attempts, one or two
devices per run. The peer returned ordinary **403 on all 8 retries**,
and observed **zero active registrations** (not a successful cleanup
test). Every expected initial 401 and corresponding retry was observed.

| Initial path | Devices | Requested → authenticated retry Expires | 401 had JAIN ClientTransaction | Authenticated retry | Result |
|---|---:|---|---|---|---|
| public register | 1 | 120 → 3600 | no | Digest username was platform, not fixture A | 403 |
| public register | 2 | 120 → 3600 for both | no | B's Call-ID/nonce retried as From A; both usernames were platform | 403×2 |
| stateful-first native control | 1 | 120 → 120 | yes | same incorrect platform Digest username | 403 |
| stateful-first native control | 2 | 120 → 120 for both | yes | B's retry still uses From A; both usernames were platform | 403×2 |
| public unregister | 1 | **0 → 3600** | no | same incorrect platform Digest username | 403 |
| stateful-first zero-expiry control | 1 | 0 → 0 | yes | same incorrect platform Digest username | 403 |

The peer saw valid challenge nonce and matching request/Digest URI in every
retry, separating address/nonce failures from the Digest principal and
logical-device routing failures.

Bytecode cross-check of these release jars:

- `SipSender`/ordinary REGISTER strategy uses the stateless transmitter.
  `ClientRegisterResponseProcessor.processReAuthentication` defaults
  Expires to 3600 if the SDK 401 has no original client transaction.
- The retry takes the zero-argument `getClientFromDevice()`, not an
  immutable device snapshot for the challenged registration. Its
  challenged Digest builder picks the username from `ToDevice`, which is
  the configured platform record here.
- The SDK challenge event reports the platform To identity. No typed
  REGISTER success/failure was published within the four-second
  observation window. In the stock `AbstractSipListener`, only 2xx and
  401 enter the typed response processor map; other final failures have
  a separate generic error-subscription lane.
- `SipLayer.getUdpSipProvider(String)` looks up the provider by IP, not
  port or device ID. This probe employed exactly one shared provider
  and did not test multi-provider collision or use it as a workaround.

## Run (isolated Linux only)

```sh
bash scripts/run-native-gb-client-baseline.sh /tmp/gb-native-sdk-baseline-fresh
```

Java 17 and the repository Maven dependencies are needed. The script uses
only freshly reserved unprivileged loopback ports, caps each run at two
fixtures, and limits process duration. Exit 0 means all observations ran
and produced wire challenges/retries, **not** that authentication passed.
No capacity ramp is warranted for this release. First fix the released
SDK's per-device identity and credentials, authenticated expiry context
including zero, and final-status reporting. Re-run SDK-native A/B,
wrong-password, renew and true unregister prechecks before attempting
a bounded ramp with one SDK provider and one independent target.

## Re-run against released Sip-Proxy 1.8.12 (2026-12-26, integration worktree)

The probe, its peer and the script were ported unchanged except for the
artifact version strings (`1.8.10` -> `1.8.12`), `timeout` -> `perl alarm`
and `paste -sd: -` for macOS. Same six bounded loopback cases, run offline
with `NATIVE_GB_JARS` from `dependency:build-classpath`.

Result: **the 1.8.10 blockers still reproduce on 1.8.12.** All 8 retries got
403 and the peer ended with `active=0` in every case. Every retry carried
the platform id (`34020000002000000001`) as Digest username
(`loginMatches=false`); in both two-device runs device B's retry was sent
with device A as From (`sameFixture=false`); public register 120 -> 3600 and
public unregister 0 -> 3600 still rewrite the authenticated retry Expires,
while the stateful-first controls keep 120/0.

Scope: simulator production code does not use the stock client path
(no `ClientCommandSender`/`@EnableSipClient` in `src/main`), so this is an
upstream defect record, not a simulator regression. Evidence directory:
`device-simulator-releases/integration-logs/native-gb-1.8.12/`.
