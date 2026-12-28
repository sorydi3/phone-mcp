# Fork notice

Fork of khimaros/mimic (GPL-3.0), upstream commit 30013eb9b7c270525278500e098d57ccfea2c590 (v0.9.0).
Imported 2026-12-26 from GitHub zip, sha256 5d5b6af7e205489338d37587ef354fb9c5bcbf98fb34ef49a3e19273aaca1820.
Purpose: hardened phone-as-MCP server. See docs/fork/ for audit and hardening plan.
License remains GPL-3.0; upstream attribution preserved.
Install only builds made from this repository: upstream releases do not include the hardening. See README.md.

## Identity

| | upstream | this fork |
| --- | --- | --- |
| app name | mimic | Phone MCP |
| applicationId | `com.khimaros.mimic` | `com.sorydi3.phonemcp` |
| intent actions | `com.khimaros.mimic.action.*` | `com.sorydi3.phonemcp.action.*` |
| signing key | upstream's | this fork's own (docs/fork/SIGNING.md) |
| first version | up to 0.9.0 at the import | 0.10.0 |

Android takes the two for different apps: neither updates or replaces the other, and they share no data.
Uninstall upstream if it is there: it lacks the hardening, and both use port 8473.

Kept from upstream on purpose:

- The Kotlin package and Gradle namespace `com.khimaros.mimic`, and names in the code such as `MimicService`.
  Android identifies the app by its applicationId alone, so renaming them would protect nothing, touch every
  source file, and make upstream fixes hard to merge. The price: components have to be written in full, as
  `com.sorydi3.phonemcp/com.khimaros.mimic.MainActivity`. The short form `com.sorydi3.phonemcp/.MainActivity`
  names a class that does not exist.
- What clients depend on: the `mimic` CLI with its `MIMIC_*` variables and `~/.config/mimic`, the
  `x-mimic-token` header, the `mimic_*` MCP tools, and the MCP server name `mimic`.

In the docs and code comments, "mimic" means this app unless it says upstream.
