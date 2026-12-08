# Paired candidate scan disposition (pre-release)

Baseline: exact image workflow 47998728519, source 37615b600f4feb6f528d1c57af67d2e1c0864d9b.
The report contains 18 High Java findings on each platform. All are in the
application layer added by the final COPY, not attributed to the Temurin base.
Installed classpath artifacts are real findings; affected feature use or
external reachability has not been demonstrated. Do not waive a finding on
the basis of low localhost exposure in this CI topology.

| Packages | Findings | Detector's compatible-range evidence / decision |
| --- | ---: | --- |
| Jackson core / databind 2.19.1 | 3 / 5 | Latest minima across these rows: 2.18.11, 2.21.7, or 2.22.3. Direct application Console/telemetry JSON usage confirmed. Candidate aligns the full 2.21 LTS family with 2.21.9 BOM, then rebuilds and rescans. |
| json-smart 2.5.1 | 1 | 2.5.2 published same-minor update; candidate pins it without removing the transitive dependency. Exposure unknown. |
| Guava 32.1.3-jre | 1 | Scanner only names 33.7.2-android. Do not substitute Android flavor in a server JVM; verify advisory affects JRE variant and obtain a supported JRE fix. Not a confirmed false positive. |
| Micrometer core 1.12.0 | 1 | 1.15.12 or 1.16.6; coordinate framework line rather than forcing the transitive jar. |
| HttpCore5 / HttpCore5-H2 5.2.4 | 1 / 1 | 5.4.3 supported candidate in report, but validate matched HTTP client/transitive versions before upgrading. |
| AssertJ core 3.25.3 | 1 | 3.27.7. Test library unexpectedly present in runtime. Trace dependency owner; remove only after verifying linker and protocol regression. |
| Spring Boot 3.3.1 | 2 | One scanner row names 3.3.11; another needs a supported 3.5.14 or 4.0.6 line. No Boot app entrypoint here; assess dependency-owned use, not a blanket exemption. |
| Spring core / expression 6.1.5 | 1 / 1 | Aligned Spring 6.2.19 can satisfy the scanner minima, but validate the framework stack as a unit. |

A successful Critical-only CI gate does not mean production release is
safe. Resolve remaining High findings or record owner-approved, applicable
dispositions and review the license output. Re-run same-image protocol and
network qualification independently of minimal Compose startup. The
scanner's license severity applies to license discovery and is not a CVE.
