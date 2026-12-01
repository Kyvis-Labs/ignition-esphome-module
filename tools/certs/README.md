# Extra CA certificates (local only)

Put PEM CA certificates (`*.crt`) here to have the tooling image trust them, for example the root of
a TLS-inspecting proxy that re-signs `repo.maven.apache.org`. Without it, Maven fails with
`PKIX path building failed` inside the container.

On Windows, export a root from the Windows certificate store and rebuild the image:

```powershell
.\scripts\tools.ps1 add-ca "<proxy root CA name>"
.\scripts\tools.ps1 image
```

Everything in this folder except this README is gitignored. Never commit a proxy CA here,
and never put private keys here.
