# SDK consumer contracts

These four in-memory fixtures come from the [Onvif-Proxy #8 tests](https://github.com/lunasaw/Onvif-Proxy/tree/cd6f5f7b7f56246bdf6ab3aab3f04b2fba1bddb2/scripts). The simulator compiles them on its test classpath against the released ONVIF client and server. Their packages allow them to exercise the SDK's package-visible wire helpers.

The four AlarmHistory JUnit classes under src/test/java/io/github/lunasaw/gb28181 and gbproxy originate from the [Sip-Proxy #82 contract tests](https://github.com/lunasaw/Sip-Proxy/tree/d875f2cce91319557252b9db85900c990a3949fd/sip-gb28181). They cover serialization, handling, correlation and client/server listeners through the published Maven libraries. Both SDK projects use Apache-2.0.

When updating the SDKs, review behavior and compatibility before changing the expected results. Keep protocol implementations in Maven dependencies. Run scripts/mock-contracts.sh from the repository root using JDK 17 and Maven.
