# Changelog

Versions follow this rule: a bug or security fix increments `0.0.X`, and new functionality
or new platform support increments `0.X.0`.

## [0.4.2] - 2027-01-02

### Security

- A peer that asked for blocks and never read them made the client hold up to 1,024 of them, 128 MiB for each
  such connection. At most 16 blocks now wait for one peer, and at most 64 pieces of metadata. A peer that
  takes nothing it is sent for as long as the idle timeout is disconnected.

### Fixed

- A download could stop for good while a seeder was connected:
  - Peers that accept requests and never answer them, but keep the connection alive, held on to the blocks they
    were asked for. Three of them were enough. Blocks are now taken back after a minute without any delivery.
    Such a peer is asked again later, for one block at a time until it delivers.
  - When a peer left or choked, what it had been asked for was not asked from peers that had nothing to do.
  - Once 32 pieces were under way that the remaining peers did not have, no other piece was started. One that
    nobody is asked for any more now makes room.
- Torrents with padding files (BEP 47) were refused as having the same file twice, because all padding of one
  size has the same name. Padding is now recognized and never written to disk. `info` and `verify` leave it
  out, and their JSON marks it with `"padding": true`.
- The same message refused torrents from programs that wrote names in an old encoding such as EUC-KR, when two
  names looked the same once read as UTF-8. Names are now compared as bytes, and such files get numbered names.
- `cancel` from a peer was ignored, and the blocks were sent anyway.
- The peer id said 0.4.0. It now follows the version.

### Changed

- Reading a block no longer goes through every file before it.

## [0.4.1] - 2026-12-24

### Security

- Before a magnet link's metadata was known, a `have` message with a huge piece index made the client
  set aside up to 256 MiB per connection. Indexes past any possible torrent now close the connection.
- 64 connections that said nothing used up every thread for blocking calls and stopped all transfers.
  Socket calls no longer share that small pool, the handshake has one overall time limit, and at most
  256 connections may be waiting to send theirs.
- One peer could keep a magnet link from ever loading by lying about the metadata size or by stopping
  halfway. Each peer now fills its own copy.
- Names and tracker messages with terminal escape sequences, line breaks or bidirectional overrides
  were printed as they were. Text output now replaces those characters.
- `AddressPolicy` looks at the IPv4 address inside NAT64 and 6to4 addresses.

### Fixed

- Disk errors were swallowed. A folder that could not be written left the download waiting forever, and
  a piece that failed to write could still count towards "every piece is verified and on disk". The
  torrent now fails: `awaitComplete` and `awaitMetadata` throw, the state is `failed`, the command
  exits with 1. The same goes for metadata that matches its hash but cannot be used.
- A magnet link did not contact its own trackers until it had the metadata, which it needed peers for,
  and ignored the peers it names (`x.pe`). Both are now used from the start.
- The first DHT lookup ran before the node had joined the network, found nothing, and was repeated only
  after five minutes. It is now repeated after two seconds, then at growing intervals, and joining is
  repeated until it works.
- Trackers were told that a magnet link without metadata had nothing left to download, which makes it a
  seeder. They are now also told at once when a download completes, and `started` is sent again if
  the first announce failed.
- `TorrentSession.close()` left its coroutines running, its waiters waiting, and the torrent could not be
  added again.
- `verify` called a file complete that had extra bytes at its end, and a download over a longer file
  left them there.
- Files that may only be read can be seeded, and torrents with more files than the process may open work.
- A tracker's percent-encoded URL (`passkey=x%2Fy`) was encoded a second time for scraping.
- IPv6 peers from a UDP tracker were read as three wrong IPv4 ones each, and IPv6 DHT contacts were
  passed on as wrong IPv4 ones. HTTP trackers' `peers6` list is now read.
- An absurd chunk size from a tracker ended its announces for good. A passing network error ended the
  DHT node, and one while accepting connections ended listening.
- Another address claiming a known DHT id kept a dead contact in the routing table.
- `create --out` could overwrite the file or folder the torrent was made from.
- `--peer` with an unknown host, a malformed `--bootstrap` and a size that overflows (`17592186044417M`)
  are reported instead of ignored.

## [0.4.0] - 2026-12-22

### Security

- DNS rebinding on tracker requests. The tracker host was checked against `AddressPolicy` after one
  lookup, but `java.net.http.HttpClient` looked the name up again when it connected, so a hostile DNS
  server could answer with a public address for the check and `127.0.0.1` for the request. HTTP and
  HTTPS announces and scrapes now go through a small built-in HTTP/1.1 client (`TrackerHttp`) that
  connects to the address that was checked, while the `Host` header, TLS SNI and certificate
  hostname check keep using the URL's name. Every resolved address is still checked, and UDP
  trackers use the same single lookup (`TrackerNet.resolveChecked`). Redirects are still never
  followed, the 1 MiB response cap stays, and a request now also has a 30 s overall deadline.
  Failing-first tests in `RebindingTest`: a resolver that answers a public IP first and 127.0.0.1
  after is looked up exactly once and only the public IP is dialed (HTTP and HTTPS scrape), the
  name reaches the tracker in the `Host` header, and chunked replies are read.

### Changed

- File names that would overwrite each other on a case-insensitive or normalization-insensitive
  filesystem (`A.txt` and `a.txt`, NFC and NFD spellings, a file `f` and a folder `F`) were written to
  the same file on macOS and Windows. They are now detected when the torrent is loaded and the later
  entry is stored as `a (1).txt` (`F (1)/` for a folder); folders that differ only in case are
  merged. Names Windows cannot store, which used to make the whole torrent fail to load, are now
  stored under a safe name instead: reserved names (`CON` to `CON_`, `nul.txt` to `nul_.txt`), a
  trailing dot or space (`trailing.` to `trailing_`) and `< > : " | ? *` or control characters
  (to `_`). The rules are the same on every platform. Names that could leave the download folder
  (`..`, `.`, empty, `/`, `\`) are still refused. `TorrentFile.diskPath`, `Metainfo.renamedFiles`
  and `Metainfo.renameWarnings()` expose the result; `verify` and `download` print a warning per
  renamed file, and `info` shows the stored name (`disk_path` in `--json`). Test
  `bothCollidingFilesKeepTheirExactBytesAfterDownload` downloads 13 clashing files over loopback
  and checks each keeps its exact bytes; without the renaming it fails on macOS.
- Peer ID prefix `-RZ0310-` to `-RZ0400-`.

## [0.3.1] - 2026-12-22

### Security

- Peers returned by a tracker announce (HTTP and UDP) now pass the same `AddressPolicy` check as
  peer exchange and DHT peers. Before, a hostile public tracker could list `127.0.0.1`, LAN or
  `169.254.169.254` addresses and the client would open TCP connections to them and send a
  BitTorrent handshake. `TrackerClient.announce(..., allowPrivate = false)` now returns only public
  peers; `--allow-private` keeps every peer as before. New test
  `trackerPeersOnPrivateAddressesAreNotDialed`.

### Changed

- Peer ID prefix `-RZ0300-` to `-RZ0310-`.

## [0.3.0] - 2026-11-26

### Added

- Tracker scrape support for HTTP/HTTPS (BEP 48) and UDP (BEP 15, `action = 2`) via
  `TrackerClient.scrape` and `TrackerClient.scrapeUrl`, enforcing the same SSRF `AddressPolicy`,
  no-redirect policy, and 1 MiB response cap as announce requests.
- `rhizome scrape <file.torrent|magnet|hex-hash> [--tracker URL] [--allow-private] [--json]`
  to query swarm seeder, leecher, and completed counts.
- Canonical RFC-compliant magnet URI encoding via `Metainfo.toMagnet()` and `Magnet.toUri()`,
  exposed through `rhizome magnet <file.torrent> [--no-trackers] [--json]` and included in
  `rhizome info`.
- Cooperative token-bucket bandwidth rate limiting (`RateLimiter`, `ClientConfig.maxDownloadBytesPerSec`,
  `ClientConfig.maxUploadBytesPerSec`) wired into peer uploads and downloads and exposed via
  `rhizome download --max-down N --max-up N`.
- Korean README (`README.ko.md`).

### Changed

- Peer ID prefix updated to `-RZ0300-`.
- Enabled `main` push and pull request triggers in CI and Repository Guard workflows.

## [0.2.0] - 2026-11-20

### Added

- Peer exchange (BEP 11). Connected peers tell each other about the rest of the swarm once a
  minute, as `ut_pex` added and dropped lists with flags. Received lists go through the same
  address policy as tracker responses, only the first 50 entries of a message are used, messages
  faster than half the interval are ignored, and a malformed list closes the connection. The
  extension handshake now carries the listening port (`p`) and client name (`v`).
- When two peers dial each other at once, both keep the connection opened by the peer with the
  higher peer id, so exactly one survives.
- DHT routing table upkeep (BEP 5). A full bucket keeps newcomers in a replacement cache instead
  of dropping them. A contact is removed after two unanswered queries in a row, or after one if
  it is questionable and a replacement is waiting. When a newcomer finds its bucket full, the
  quietest questionable contact is pinged first. `DhtNode.maintain()` refreshes buckets untouched
  for 15 minutes with a lookup for a random id in their range and pings the contacts that are
  still questionable. `DhtNode.startMaintenance()` runs it every minute, and `download` turns it on.
- `rhizome create` makes a torrent from a file or folder, hashing as a stream. It picks a piece
  size automatically, refuses symbolic links and unsafe names, supports `--tracker` and
  `--private`, and always writes the same bytes for the same input.
- `rhizome verify` checks data on disk against a torrent without writing anything, and reports
  missing pieces and incomplete files. It exits with 1 unless every piece checks out.
- `--json` on every command. `download --json` prints one JSON object per line.
- `rhizome version`, and `lookup --allow-private` for DHT networks on private addresses.
- `TorrentSession.status()`, `TorrentSession.pexPeersLearned`, `PieceStore` read-only mode,
  and an `isPrivate` option on `Metainfo.create`.

### Changed

- Private torrents (BEP 27) no longer announce to or look up peers on the DHT, and do not use
  peer exchange.
- Unknown command line options are now an error instead of being ignored.
- The peer id prefix is `-RZ0200-`.

### Fixed

- A base32 magnet hash containing a character that grows when uppercased, such as `ﬃ`, crashed
  the parser with an out-of-bounds write. It is now rejected.
- Hex info hashes accepted digits from other scripts, such as fullwidth letters. Only ASCII is
  accepted now.
- A multi-file torrent whose file lengths add up past 2^63 raised an arithmetic error instead of
  being rejected as invalid.
- The Bencode encoder wrote dictionary keys outside ISO-8859-1 as `?`, which could produce
  duplicate keys. Such keys are now refused.

## 0.1.0

First release.

- Torrent files and magnet links, with metadata fetched from peers (BEP 3, 9 and 10).
- The peer wire protocol, with rarest-first picking, request pipelining and endgame.
- HTTP and UDP trackers (BEP 3, 15 and 23).
- A Kademlia DHT node (BEP 5).
- Hardening against hostile torrents, peers, trackers and DHT nodes.
