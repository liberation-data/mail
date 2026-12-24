# Mark certificate roots

The only roots Mail trusts for BIMI mark certificates (Verified Mark Certificates and Common Mark Certificates):
the roots of the Mark Verifying Authorities on the BIMI Group's issuer list, https://bimigroup.org/vmc/ (read
2026-12-18: DigiCert, GlobalSign, GoDaddy, SSL.com). Never the system's trust store. `MarkCertificates.BUNDLED`
lists each file with its SHA-256 fingerprint; if any file is missing or doesn't match, Mail trusts no root at all
(so shows no logos) and says so in its log, and a unit test fails.

Each was downloaded from the CA's own site over HTTPS on 2026-12-18 and its fingerprint checked against the value the
CA publishes (and, for DigiCert, against the BIMI Group's copy too). SHA-256 over the DER certificate:

| File | Subject CN | Downloaded from | SHA-256 | Checked against |
|---|---|---|---|---|
| `digicert-verified-mark-root-ca.pem` | DigiCert Verified Mark Root CA | https://cacerts.digicert.com/DigiCertVerifiedMarkRootCA.crt | `50:43:86:C9:EE:89:32:FE:CC:95:FA:DE:42:7F:69:C3:E2:53:4B:73:10:48:9E:30:0F:EE:44:8E:33:C4:6B:42` | SHA-256 on https://knowledge.digicert.com/general-information/digicert-trusted-root-authority-certificates; the same certificate as https://bimigroup.org/certs/digicert.pem |
| `globalsign-verified-mark-root-r42.pem` | GlobalSign Verified Mark Root R42 | https://secure.globalsign.com/cacert/gsverifiedmarkrootr42.crt (the link the BIMI Group gives) | `CD:12:2C:B8:77:C6:92:8B:90:17:B0:F0:B8:0D:BD:50:81:96:30:0B:BD:03:CD:73:56:C3:BE:EF:52:4E:7E:0B` | GlobalSign publishes only a SHA-1 thumbprint, `37:EB:5E:FE:12:99:47:7C:F8:C4:E8:94:64:4E:56:D1:DA:D7:69:96`, on https://support.globalsign.com/ca-certificates/root-certificates/globalsign-root-certificates: it matches |
| `godaddy-verified-mark-root-ca-vmcr1.pem` | GoDaddy Verified Mark Root CA - VMCR1 | https://certs.godaddy.com/repository/gd_vmark_root_ca-vmcr1.crt.pem | `6A:E4:F0:B0:6B:18:7A:7F:C2:B5:81:5D:25:2B:63:76:29:73:4A:E6:4A:40:9C:CB:B5:3B:14:A3:52:56:3D:61` | SHA-256 on https://certs.godaddy.com/repository |
| `sslcom-vmc-ecc-root-ca-2024.pem` | SSL.com VMC ECC Root CA 2024 | https://ssl.com/repo/certs/SSL.com-VMC-Root-2024-ECC.pem | `1B:82:E7:F4:91:0B:51:E3:E8:02:A4:93:AC:DC:17:FF:58:EA:C8:B9:EB:7C:09:B5:2A:C6:CD:2E:FB:83:59:8C` | SHA-256 on https://www.ssl.com/repository/ |
| `sslcom-vmc-rsa-root-ca-2024.pem` | SSL.com VMC RSA Root CA 2024 | https://ssl.com/repo/certs/SSL.com-VMC-Root-2024-RSA.pem | `8F:9D:1B:76:98:88:67:82:A5:99:B4:85:10:65:1C:66:A1:AA:0C:5C:A3:19:20:97:BD:C6:85:34:15:4B:D3:0D` | SHA-256 on https://www.ssl.com/repository/ |

Not here: Entrust and Sectigo, which the BIMI Group's list doesn't name as Mark Verifying Authorities today (the
list admits only root issuers, not CAs with a subordinate under another authority's root).

To add or replace one: download it from the CA's own site, check its fingerprint against the CA's published value,
add the file and its SHA-256 to `MarkCertificates.BUNDLED` and to this table, and note the date.

Check: `openssl x509 -in <file> -noout -subject -fingerprint -sha256`.

## The Certificate Transparency log

A mark certificate must also carry the signature of a log it was made public in (`CtLogs`). The BIMI Group's Minimum
Security Requirements for Issuance of Mark Certificates (11 June 2026, https://bimigroup.org/resources/VMC_Requirements_latest.pdf)
name one, in Appendix F, read 2026-12-25: DigiCert's Gorgon, https://gorgon.ct.digicert.com/. Its public key wasn't found
published anywhere, so it was worked out, and proved, from what it signs:

- A log's id is the SHA-256 of its public key. The mark certificates that eight well-known domains publish, issued by
  DigiCert, GlobalSign and SSL.com, all name one log: `555953ae309600806cd2eb5208a6c99e931828ac1056b4421c5536154c5f75ac`.
- An ECDSA signature leaves two possible keys. Of the two for the log's own signed tree head
  (`/log/ct/v1/get-sth`), one has that id. No other key can.

A unit test checks real certificates from three CAs with it. When the group names another log, its key goes in `CtLogs`:
until then a certificate only in that one shows no logo.
