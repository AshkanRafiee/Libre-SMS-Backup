# Libre SMS Backup archive compatibility

The file suffix is a hint. Identify the container from the first eight ASCII
bytes and the following one-byte version. All multibyte integers below are big
endian. The container version is independent of the JSON payload schema (2).

| Container | Written by | Payload |
| --- | --- | --- |
| `LSMBK002`, 2 | All versions for plaintext | UTF-8 JSON through EOF |
| `LSMBK002`, 2 | Before 1.2.0 for encrypted files | One AES-GCM operation with the exact JSON header as associated data, then its 16-byte tag |
| `LSMBK003`, 3 | 1.2.0 and later for encrypted files | Authenticated frames described below |

After the version comes a four-byte length and that many bytes of UTF-8 JSON
header (maximum 64 KiB). The header identifies `format` (`LSMBK`), `version`
and `encryption` (`none` or `password`). A missing encryption field in a v2
header indicates password protection. V3 requires `password` explicitly.

## V3 framing

Derive the 256-bit archive key with PBKDF2-HMAC-SHA256 using the password,
the Base64-decoded `kdf.salt` and `kdf.iterations`. The writer generates a new
16-byte salt and a new 12-byte `cipher.iv` for each archive. The IV in the
header is Base64 encoded. The writer currently uses 100,000 iterations.

Each frame consists of a four-byte plaintext length `n`, `n` bytes of AES-256-GCM
ciphertext, and a 16-byte authentication tag. Frame numbers start at zero and
are implicit. For frame `i`:

- Nonce: XOR the last eight bytes of the decoded archive IV with `uint64(i)`.
- Associated data: the exact original bytes from the magic through the end of
  the JSON header (including version and length), then `uint64(i)` and `uint32(n)`.
  Never reserialize the JSON to construct this input.
- `cipher.chunkBytes` is 65,536. All data frames are this size except that the
  last may be shorter. The next frame after a short frame must be the end frame.
- A separate frame with `n = 0` and a valid tag is mandatory, including for
  exact multiples of the chunk size. Require immediate EOF after that frame.

Reject invalid sizes before allocating buffers. The current payload budget is
32 GiB of JSON, excluding framing. Legacy encrypted reads retain separate
provider-dependent limits. Do not expose a preview or write any records until
the entire archive has been authenticated (if encrypted) and the staged JSON
has passed inspection. Import from that same private stage, not a reopened URI.
