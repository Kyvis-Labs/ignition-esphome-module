# Public signing material

This folder holds only **public** files for the self-signed `CN=lokomoti` module signing certificate:

| File | Content |
|---|---|
| `lokomoti-signing.crt` | Certificate (PEM) |
| `lokomoti-signing.p7b` | PKCS#7 chain (DER) embedded in signed modules by the signer |
| `lokomoti-signing.sha256` | Certificate SHA-256 fingerprint, used to verify signed modules |

The private keystore is never stored here. See [docs/module-signing.md](../docs/module-signing.md).

To check a signed module yourself:

```powershell
.\scripts\tools.ps1 verify path\to\ESP-Home-device-driver-signed.modl
```
