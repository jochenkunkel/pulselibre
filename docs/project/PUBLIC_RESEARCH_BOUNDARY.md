# Public repository boundary

`pulselibre` is the public product repository. Detailed research notes, offline
protocol/FIT analysis tools and raw capture data belong in the private
`pulselibre-research` repository. The `Public research-boundary check` in Android
CI rejects known private paths, listed research-only tools (including offline
Garmin HCI/FileAccess and FIT replay analyzers and local reports over health
database backups), and raw FIT/btsnoop/pcap capture files. Production app code
and synthetic app/product regression tests remain in the public repository.

The gate intentionally has no automatic fixture exception. If a reproducible
synthetic fixture is approved for public Git, update the rule and its tests in
the same reviewed change, and document its synthetic provenance. Never use this
as a substitute for inspecting data, secrets, commit history, PR metadata, or
GitHub artifacts. This check only protects tracked paths in the current tree;
it does not rewrite history or inspect GitHub-hosted artifacts.
