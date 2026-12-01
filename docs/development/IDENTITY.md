# Development identity and lineage

Keep upstream packages and normal merge ancestry. The ordinary upstream build
uses `dev.davidv.translator`. The hardened development build uses
`org.collieglot.translator.dev` and the label Collieglot Dev. The hardened
production build uses `org.collieglot.translator` and the label Collieglot.
All three use the same source namespace and distinct Android application IDs.
Derive provider authorities from the running application's ID.

Build, sign, and publish production artifacts with the
[Collieglot release workflow](../release/README.md). Record the upstream base
and retirement conditions for downstream hooks and verify them after upstream
merges.
