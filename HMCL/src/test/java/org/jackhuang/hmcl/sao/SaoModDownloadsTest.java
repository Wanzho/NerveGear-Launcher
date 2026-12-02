/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2026 huangyuhui <huanghongxun2008@126.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.jackhuang.hmcl.sao;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.glavo.url.WebURL;
import org.jackhuang.hmcl.download.DownloadCandidate;
import org.jackhuang.hmcl.download.DownloadCandidates;
import org.jackhuang.hmcl.download.HMCLDownloadProvider;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/// Local HTTP integration tests exercise the production HMCL transfer, without public network or JavaFX.
@NotNullByDefault
class SaoModDownloadsTest {
    /// Disposable staging and destination files.
    @TempDir Path temporary;

    /// A standalone quick dependency begins its own measured one-file stage even when its bytes were cached.
    @Test void officialQuickSourceReportsOneFile() throws Exception {
        String body = "verified local copy";
        SaoPackManifest.PackFile source = new SaoPackManifest.PackFile("mods/official.jar",
                SaoPackArchive.sha1(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))), body.length(),
                null, List.of("https://cdn.modrinth.com/data/Fixture1/versions/Fixture2/official.jar"));
        Path target = Files.writeString(temporary.resolve("official.jar"), body);
        List<SaoInstallProgress> snapshots = new ArrayList<>();
        try (SaoModDownloads downloads = new SaoModDownloads(urls -> { throw new AssertionError("Unexpected remote lookup"); },
                snapshots::add, transfer -> assertEquals("existing", transfer.finalHost()), Set.of())) {
            downloads.downloadOfficialMod(source, target);
        }
        assertEquals(1, snapshots.get(0).totalFiles());
        assertEquals(0, snapshots.get(0).completedFiles());
        SaoInstallProgress last = snapshots.get(snapshots.size() - 1);
        assertEquals(1, last.completedFiles());
        assertEquals(body.length(), last.bytesDone());
        assertEquals(0, last.networkBytes());
    }

    /// A matching local JAR stops only its own pending transfer; rejections and duplicate drops leave the rest active.
    @Test void localModCompletesItsInFlightDownload() throws Exception {
        try (LocalServer server = new LocalServer()) {
            var slow = strongFile("FancyMenu", "correct local file");
            var other = strongFile("other", "unrelated remote file");
            CountDownLatch pending = new CountDownLatch(1);
            CountDownLatch otherPending = new CountDownLatch(1);
            CountDownLatch releaseOther = new CountDownLatch(1);
            CountDownLatch releaseSlow = new CountDownLatch(1);
            AtomicInteger slowRequests = new AtomicInteger();
            AtomicInteger otherRequests = new AtomicInteger();
            server.server.createContext("/FancyMenu.jar", exchange -> {
                slowRequests.incrementAndGet();
                try {
                    exchange.sendResponseHeaders(200, slow.size());
                    exchange.getResponseBody().write('c');
                    exchange.getResponseBody().flush();
                    pending.countDown();
                    releaseSlow.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally { exchange.close(); }
            });
            server.server.createContext("/other.jar", exchange -> {
                otherRequests.incrementAndGet();
                otherPending.countDown();
                try {
                    if (releaseOther.await(9, TimeUnit.SECONDS)) send(exchange, 200, "unrelated remote file");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally { exchange.close(); }
            });
            var evidence = new CopyOnWriteArrayList<SaoModDownloads.Transfer>();
            CountDownLatch supplied = new CountDownLatch(1);
            try (SaoModDownloads downloads = new SaoModDownloads(urls -> loopback(server, urls,
                    Duration.ofSeconds(urls.get(0).endsWith("/FancyMenu.jar") ? 2 : 10)),
                    snapshot -> { }, transfer -> {
                        evidence.add(transfer);
                        if (transfer.path().equals(slow.path())) supplied.countDown();
                    }, Set.of("127.0.0.1"))) {
                Path instance = temporary.resolve("instance");
                Path local = Files.createDirectories(temporary.resolve("input")).resolve("FancyMenu.jar");
                Path target = temporary.resolve("install/FancyMenu.jar");
                Path untouched = temporary.resolve("install/other.jar");
                downloads.useLocalModRoot(instance);
                SaoLocalModSupply source = Objects.requireNonNull(downloads.localMods());
                ExecutorService installer = Executors.newSingleThreadExecutor();
                try {
                    Future<?> batch = installer.submit(() -> downloads.withLocalMods(true, () -> {
                        downloads.downloadAll(Map.of(slow, target, other, untouched));
                        return true;
                    }));
                    assertTrue(pending.await(4, TimeUnit.SECONDS));
                    assertTrue(otherPending.await(4, TimeUnit.SECONDS));
                    assertTrue(source.accepts(List.of(local)));
                    assertFalse(source.accepts(List.of(temporary.resolve("NerveGear-Launcher-0.1.4.jar"))));
                    assertFalse(source.accepts(List.of(temporary.resolve("pack.zip"))));
                    Files.writeString(local, "corrupt local file");
                    assertThrows(IOException.class, () -> source.supply(local));
                    assertFalse(Files.exists(target));
                    Files.writeString(local, "correct local file");
                    source.supply(local);
                    source.supply(local);
                    assertTrue(supplied.await(6, TimeUnit.SECONDS));
                    assertEquals("correct local file", Files.readString(target));
                    assertFalse(Files.exists(untouched));
                    assertFalse(batch.isDone());
                    releaseOther.countDown();
                    batch.get(6, TimeUnit.SECONDS);
                    assertEquals("unrelated remote file", Files.readString(untouched));
                    assertEquals(1, slowRequests.get());
                    assertEquals(1, otherRequests.get());
                    assertTrue(evidence.stream().anyMatch(file -> file.path().equals(slow.path()) && file.finalHost().equals("local-mod")));
                    assertFalse(source.available());
                    try (var paths = Files.walk(temporary)) {
                        assertTrue(paths.noneMatch(path -> path.getFileName().toString().endsWith(".part")));
                    }
                } finally {
                    releaseSlow.countDown();
                    releaseOther.countDown();
                    installer.shutdownNow();
                }
            }
        }
    }

    /// A drop after failure persists to retry, while the already verified files survive a second failed attempt.
    @Test void localModAfterFailureIsReusedWithoutReDownloadingVerifiedFiles() throws Exception {
        try (LocalServer server = new LocalServer()) {
            var localFile = strongFile("FancyMenu", "supplied through drop");
            var ready = strongFile("ready", "fetched only once");
            var last = strongFile("last", "succeeds on the third try");
            AtomicInteger localRequests = new AtomicInteger();
            AtomicInteger readyRequests = new AtomicInteger();
            AtomicInteger lastRequests = new AtomicInteger();
            server.server.createContext("/FancyMenu.jar", exchange -> {
                localRequests.incrementAndGet();
                send(exchange, 404, "");
            });
            server.server.createContext("/ready.jar", exchange -> {
                readyRequests.incrementAndGet();
                send(exchange, 200, "fetched only once");
            });
            server.server.createContext("/last.jar", exchange -> {
                int attempt = lastRequests.incrementAndGet();
                send(exchange, attempt < 3 ? 404 : 200, attempt < 3 ? "" : "succeeds on the third try");
            });
            Path instance = temporary.resolve("instance");
            Path zip = temporary.resolve("pack.zip");
            var manifest = new SaoPackManifest("0.8.3", "1.20.1", "47.1.106", "", List.of(localFile, ready, last), List.of());
            try (var output = new java.util.zip.ZipOutputStream(Files.newOutputStream(zip))) {
                output.putNextEntry(new java.util.zip.ZipEntry(SaoPackManifest.NAME));
                output.write(manifest.toJson().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
            SaoPackArchive pack = SaoPackArchive.open(zip);
            try (SaoModDownloads downloader = new SaoModDownloads(urls -> loopback(server, urls, Duration.ofSeconds(2)),
                    snapshot -> { }, transfer -> { }, Set.of("127.0.0.1"))) {
                downloader.useLocalModRoot(instance);
                SaoLocalModSupply source = Objects.requireNonNull(downloader.localMods());
                var installer = new SaoPackInstaller(instance, downloader, Map.of(), (label, amount) -> { });
                assertThrows(IOException.class, () -> downloader.withLocalMods(true, () -> installer.apply(pack, false)));
                Path local = Files.writeString(temporary.resolve("FancyMenu.jar"), "supplied through drop");
                source.supply(local);
                source.supply(local);
                assertThrows(IOException.class, () -> downloader.withLocalMods(true, () -> installer.apply(pack, false)));
                assertEquals(1, localRequests.get());
                assertEquals(1, readyRequests.get());
                assertEquals(2, lastRequests.get());
                downloader.withLocalMods(true, () -> installer.apply(pack, false));
                assertEquals(1, localRequests.get());
                assertEquals(1, readyRequests.get());
                assertEquals(3, lastRequests.get());
                assertEquals("supplied through drop", Files.readString(instance.resolve(localFile.path())));
                assertFalse(Files.exists(instance.resolve(SaoPackInstaller.DOWNLOAD_CACHE)));
            }
        }
    }

    /// A hashless supplemental slot is unavailable; an authenticated quick inventory may supply its SHA-256 instead.
    @Test void localSupplyRequiresAStrongDigestFromTheTrustedManifest() throws Exception {
        var file = file("FancyMenu", "correct bytes");
        Path jar = Files.writeString(temporary.resolve("FancyMenu.jar"), "correct bytes");
        var supply = new SaoLocalModSupply(temporary.resolve("instance"));
        supply.begin(List.of(file), null);
        assertFalse(supply.accepts(List.of(jar)));
        supply.begin(List.of(file), "0".repeat(64));
        assertTrue(supply.accepts(List.of(jar)));
        assertThrows(IOException.class, () -> supply.supply(jar));
        supply.begin(List.of(file), SaoUpdates.sha256(jar));
        supply.supply(jar);
        Path staged = temporary.resolve("staged.jar");
        assertTrue(supply.copy(Objects.requireNonNull(supply.lookup(file)), staged));
        assertEquals("correct bytes", Files.readString(staged));
    }

    /// Queue preparation starts largest jars first, preserving insertion order for equal sizes.
    @Test void largestFilesAreSubmittedFirst() throws Exception {
        Map<SaoPackManifest.PackFile, Path> files = new LinkedHashMap<>();
        for (String body : List.of("a", "bbbb", "cc", "dddd", "eee"))
            files.put(file(body, body), temporary.resolve(body));
        assertEquals(List.of(4L, 4L, 3L, 2L, 1L), SaoModDownloads.largestFirst(files).stream()
                .map(item -> item.getKey().size()).toList());
        assertEquals(List.of("bbbb", "dddd", "eee", "cc", "a"), SaoModDownloads.largestFirst(files).stream()
                .map(item -> item.getValue().getFileName().toString()).toList());
    }

    /// The real bounded executor fills its first six slots with the six largest inputs.
    @Test void largestFilesOccupyFirstWorkerWave() throws Exception {
        Map<SaoPackManifest.PackFile, Path> files = new LinkedHashMap<>();
        for (int size : List.of(1, 4, 2, 8, 3, 7, 5, 6)) {
            String body = "x".repeat(size);
            files.put(file("wave" + size, body), temporary.resolve("wave" + size));
        }
        CountDownLatch firstWave = new CountDownLatch(6), release = new CountDownLatch(1);
        List<Long> started = new CopyOnWriteArrayList<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<?> batch = caller.submit(() -> {
                SaoModDownloads.runBatch((file, target) -> {
                    started.add(file.size()); firstWave.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Wave was not released");
                }, files);
                return null;
            });
            assertTrue(firstWave.await(5, TimeUnit.SECONDS));
            assertEquals(Set.of(3L, 4L, 5L, 6L, 7L, 8L), new HashSet<>(started));
            release.countDown(); batch.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); caller.shutdownNow(); }
    }

    /// Real pack transfers count parallel payload only once and preserve size/hash verification and request evidence.
    @Test void segmentedPackProgressCountsNetworkBytesOnce() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String content = "abcdefghij".repeat(950_001);
            byte @Unmodifiable [] body = content.getBytes(StandardCharsets.UTF_8);
            AtomicInteger segments = new AtomicInteger();
            server.server.createContext("/large", exchange -> {
                try {
                    @Nullable String range = exchange.getRequestHeaders().getFirst("Range");
                    int first = 0, last = body.length - 1;
                    if (range != null) {
                        String[] bounds = range.substring(6).split("-");
                        first = Integer.parseInt(bounds[0]); last = Integer.parseInt(bounds[1]);
                        exchange.getResponseHeaders().set("Content-Range", "bytes " + first + "-" + last + "/" + body.length);
                        exchange.getResponseHeaders().set("ETag", "\"pack\"");
                        if (last > 0) segments.incrementAndGet();
                    }
                    exchange.sendResponseHeaders(range == null ? 200 : 206, last - first + 1);
                    exchange.getResponseBody().write(body, first, last - first + 1);
                } catch (IOException ignored) { }
                finally { exchange.close(); }
            });
            List<SaoInstallProgress> snapshots = new CopyOnWriteArrayList<>();
            List<SaoModDownloads.Transfer> transfers = new CopyOnWriteArrayList<>();
            Path target = temporary.resolve("pack.jar");
            try (SaoModDownloads downloads = downloader(server, List.of("/large"), snapshots, transfers, 0)) {
                downloads.downloadAll(Map.of(file("pack", content), target));
            }
            assertEquals(4, segments.get()); assertArrayEquals(body, Files.readAllBytes(target));
            SaoModDownloads.Transfer transfer = transfers.get(0);
            assertTrue(transfer.verified()); assertEquals(body.length, transfer.networkBytes());
            assertEquals(6, transfer.attempts().size());
            assertEquals(5, transfer.attempts().stream().filter(attempt -> attempt.status() == 206).count());
            SaoInstallProgress last = snapshots.get(snapshots.size() - 1);
            assertEquals(body.length, last.bytesDone()); assertEquals(body.length, last.networkBytes());
            assertNoTemporaryFiles();
        }
    }

    /// The final few files are named with the host that actually returned their body.
    @Test void remainingFileLabelIncludesResponseHost() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String body = "label payload";
            server.server.createContext("/file", exchange -> send(exchange, 200, body));
            List<SaoInstallProgress> snapshots = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = downloader(server, List.of("/file"), snapshots, new CopyOnWriteArrayList<>(), 0)) {
                downloads.downloadAll(Map.of(file("named", body), temporary.resolve("named.jar")));
            }
            assertTrue(snapshots.stream().anyMatch(snapshot -> snapshot.label().contains("剩下 1 个")
                    && snapshot.label().contains("named.jar") && snapshot.label().contains("127.0.0.1")));
        }
    }

    /// CDN ordering is locale-independent and stable, with no MCIM file requests or lost encoded URLs.
    @Test void modrinthFirstOrderingPreservesOriginalsAndEncodedPaths() {
        HMCLDownloadProvider provider = new HMCLDownloadProvider("https://bmclapi2.bangbang93.com");
        String path = "/files/1234/567/a%20b+1.jar";
        String media = "https://mediafilez.forgecdn.net" + path;
        String edge = "https://edge.forgecdn.net" + path;
        String modrinth = "https://cdn.modrinth.com/data/abc/versions/def/mod.jar";
        String second = "https://cdn.modrinth.com/data/abc/versions/ghi/mod.jar";
        assertEquals(List.of(modrinth, second, media, edge),
                urls(provider.getPackDownloadCandidates(List.of(edge, media, modrinth, media, second))));
        assertEquals(List.of(media, edge), urls(provider.getPackDownloadCandidates(List.of(edge, media))));
        assertEquals(List.of(modrinth), urls(provider.getPackDownloadCandidates(List.of(modrinth))));
        // Raw brackets in a file name must not break host ordering (E-2).
        String bracketMedia = "https://mediafilez.forgecdn.net/files/1/2/[1.20.1]Foo.jar", bracketModrinth = "https://cdn.modrinth.com/data/a/versions/b/[1.20.1]Foo.jar";
        assertEquals(List.of(bracketModrinth, bracketMedia), urls(provider.getPackDownloadCandidates(List.of(bracketMedia, bracketModrinth))));
        assertTrue(provider.getPackDownloadCandidates(List.of(media)).getCandidates().stream()
                .allMatch(candidate -> candidate.retry() == 2 && Duration.ofSeconds(10).equals(candidate.readTimeout())));
    }

    /// A trickling body is disconnected after a short test window and switches candidate without retries.
    @Test void lowSpeedFallsBackWithoutRetryingStalledHost() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String content = "x".repeat(128 * 1024);
            AtomicInteger slowRequests = new AtomicInteger();
            server.server.createContext("/slow", exchange -> {
                slowRequests.incrementAndGet();
                try {
                    exchange.sendResponseHeaders(200, content.length());
                    for (int i = 0; i < 100; i++) {
                        exchange.getResponseBody().write(new byte[256]); exchange.getResponseBody().flush(); Thread.sleep(40);
                    }
                } catch (IOException ignored) { }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            });
            server.server.createContext("/fast", exchange -> send(exchange, 200, content));
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = new SaoModDownloads(ignored -> DownloadCandidates.of(List.of(
                    new DownloadCandidate(WebURL.parse(server.url("/slow")), null, 2, Duration.ofSeconds(2), Duration.ofSeconds(1)),
                    new DownloadCandidate(WebURL.parse(server.url("/fast")), null, 0, Duration.ofSeconds(2), Duration.ofSeconds(1)))),
                    snapshot -> { }, results::add, Set.of("127.0.0.1"), Duration.ofMillis(250), 100 * 1024)) {
                downloads.downloadAll(Map.of(file("slow", content), temporary.resolve("mods/slow.jar")));
            }
            assertEquals(1, slowRequests.get()); assertEquals(1, results.get(0).stalls().size());
            assertEquals(2, results.get(0).attempts().size()); assertTrue(results.get(0).verified());
            assertEquals(content, Files.readString(temporary.resolve("mods/slow.jar"))); assertNoTemporaryFiles();
        }
    }

    /// A slow only source is not cut off: with no other host left, the transfer keeps going and verifies.
    @Test void slowOnlySourceIsNotCutOff() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String content = "x".repeat(16 * 1024);
            server.server.createContext("/slow", exchange -> {
                try {
                    exchange.sendResponseHeaders(200, content.length());
                    for (int i = 0; i < 64; i++) {
                        exchange.getResponseBody().write(content.substring(i * 256, i * 256 + 256).getBytes(StandardCharsets.UTF_8));
                        exchange.getResponseBody().flush(); Thread.sleep(20);
                    }
                } catch (IOException ignored) { }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            });
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = new SaoModDownloads(ignored -> DownloadCandidates.of(List.of(
                    new DownloadCandidate(WebURL.parse(server.url("/slow")), null, 0, Duration.ofSeconds(2), Duration.ofSeconds(1)))),
                    snapshot -> { }, results::add, Set.of("127.0.0.1"), Duration.ofMillis(250), 100 * 1024)) {
                downloads.downloadAll(Map.of(file("slow", content), temporary.resolve("mods/slow.jar")));
            }
            assertTrue(results.get(0).verified()); assertEquals(0, results.get(0).stalls().size());
            assertEquals(content, Files.readString(temporary.resolve("mods/slow.jar"))); assertNoTemporaryFiles();
            assertEquals(SaoModDownloads.LAST_SOURCE_RETRY, SaoModDownloads.patientLastSource(DownloadCandidates.of(List.of(
                    new DownloadCandidate(WebURL.parse(server.url("/a")), null, 2, null, null)))).getCandidates().get(0).retry());
        }
    }

        /// A silent response body cannot occupy a worker until the long socket timeout or trigger same-host retries.
    @Test void silentBodyStallsAndFallsBack() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String content = "x".repeat(65536); AtomicInteger silentRequests = new AtomicInteger();
            server.server.createContext("/silent", exchange -> {
                silentRequests.incrementAndGet();
                try {
                    exchange.sendResponseHeaders(200, content.length());
                    exchange.getResponseBody().flush(); Thread.sleep(1500);
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { exchange.close(); }
            });
            server.server.createContext("/fast", exchange -> send(exchange, 200, content));
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = new SaoModDownloads(ignored -> DownloadCandidates.of(List.of(
                    new DownloadCandidate(WebURL.parse(server.url("/silent")), null, 2, Duration.ofSeconds(2), Duration.ofMillis(600)),
                    new DownloadCandidate(WebURL.parse(server.url("/fast")), null, 0, Duration.ofSeconds(2), Duration.ofSeconds(2)))),
                    snapshot -> { }, results::add, Set.of("127.0.0.1"), Duration.ofMillis(150), 100 * 1024)) {
                downloads.downloadAll(Map.of(file("silent", content), temporary.resolve("mods/silent.jar")));
            }
            assertEquals(1, silentRequests.get()); assertEquals(1, results.get(0).stalls().size());
            assertEquals(0, results.get(0).stalls().get(0).bytes());
            assertEquals(2, results.get(0).attempts().size()); assertTrue(results.get(0).verified()); assertNoTemporaryFiles();
        }
    }

    /// A correct destination is verified again locally but never fetched, even through the direct engine API.
    @Test void alreadyVerifiedFileIsNotDownloaded() throws Exception {
        Path destination = temporary.resolve("mods/a.jar"); Files.createDirectories(destination.getParent());
        Files.writeString(destination, "jar");
        List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
        try (SaoModDownloads downloads = new SaoModDownloads(ignored -> DownloadCandidates.of("https://example.invalid/a.jar"),
                snapshot -> { }, results::add, Set.of("127.0.0.1"))) {
            downloads.downloadAll(Map.of(file("a", "jar"), destination));
        }
        assertEquals("existing", results.get(0).finalHost()); assertEquals(0, results.get(0).networkBytes());
        assertTrue(results.get(0).attempts().isEmpty()); assertTrue(results.get(0).verified()); assertNoTemporaryFiles();
    }

    /// A mirror with the right size but wrong SHA-1 is rejected once, then the original succeeds.
    @Test void wrongHashFallsBackAndUserAgentSurvivesRedirects() throws Exception {
        try (LocalServer server = new LocalServer()) {
            List<String> seen = new CopyOnWriteArrayList<>();
            List<String> agents = new CopyOnWriteArrayList<>();
            server.server.createContext("/mirror", exchange -> {
                seen.add("mirror"); agents.add(Objects.requireNonNull(exchange.getRequestHeaders().getFirst("User-Agent"))); send(exchange, 200, "BAD");
            });
            server.server.createContext("/original", exchange -> {
                seen.add("original"); agents.add(Objects.requireNonNull(exchange.getRequestHeaders().getFirst("User-Agent")));
                exchange.getResponseHeaders().set("Location", server.url("/payload")); send(exchange, 302, "");
            });
            server.server.createContext("/payload", exchange -> {
                seen.add("payload"); agents.add(Objects.requireNonNull(exchange.getRequestHeaders().getFirst("User-Agent"))); send(exchange, 200, "jar");
            });
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            List<SaoInstallProgress> snapshots = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = downloader(server, List.of("/mirror", "/original"), snapshots, results, 2)) {
                Path destination = temporary.resolve("mods/a.jar");
                downloads.downloadAll(Map.of(file("a", "jar"), destination));
                assertEquals("jar", Files.readString(destination));
            }
            assertEquals(List.of("mirror", "original", "payload"), seen);
            assertTrue(agents.stream().allMatch(SaoModDownloads.USER_AGENT::equals));
            assertTrue(SaoModDownloads.USER_AGENT.startsWith("NerveGear-Launcher/"));
            assertEquals(List.of(200, 302, 200), results.get(0).attempts().stream().map(SaoInstallProgress.Attempt::status).toList());
            assertTrue(results.get(0).verified());
            SaoInstallProgress last = snapshots.get(snapshots.size() - 1);
            assertEquals(1, last.completedFiles()); assertEquals(1, last.totalFiles());
            assertEquals(3, last.bytesDone()); assertEquals(3, last.totalBytes());
            assertEquals(6, last.networkBytes(), "Retransfers are counted as network traffic, not verified bytes");
            assertEquals(0, last.bytesPerSecond());
            assertNoTemporaryFiles();
        }
    }

    /// Every failed file and actual host is reported; no partial destination jar or temporary sibling survives.
    @Test void allHostsFailReportsEveryFileAndLeavesNoPartialJar() throws Exception {
        try (LocalServer server = new LocalServer()) {
            server.server.createContext("/mirror", exchange -> send(exchange, 404, "missing"));
            server.server.createContext("/original", exchange -> send(exchange, 404, "missing"));
            List<SaoInstallProgress> snapshots = new CopyOnWriteArrayList<>();
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = downloader(server, List.of("/mirror", "/original"), snapshots, results, 0)) {
                Map<SaoPackManifest.PackFile, Path> files = new LinkedHashMap<>();
                files.put(file("a", "jar"), temporary.resolve("mods/a.jar"));
                files.put(file("b", "jar"), temporary.resolve("mods/b.jar"));
                IOException failure = assertThrows(IOException.class, () -> downloads.downloadAll(files));
                assertTrue(failure.getMessage().contains("mods/a.jar"));
                assertTrue(failure.getMessage().contains("mods/b.jar"));
                assertTrue(failure.getMessage().contains("hosts tried: 127.0.0.1"));
            }
            assertFalse(Files.exists(temporary.resolve("mods/a.jar")));
            assertFalse(Files.exists(temporary.resolve("mods/b.jar")));
            assertEquals(2, results.size());
            assertTrue(results.stream().allMatch(result -> !result.verified() && result.attempts().size() == 2));
            SaoInstallProgress last = snapshots.get(snapshots.size() - 1);
            assertEquals(SaoInstallProgress.Stage.FAILED, last.stage());
            assertEquals(2, last.failures().size()); assertEquals(0, last.completedFiles());
            assertNoTemporaryFiles();
        }
    }

    /// A truncated response retains HMCL's partial context and resumes using Range + If-Range after backoff.
    @Test void interruptedResponseResumesAndVerifiesWholeFile() throws Exception {
        try (LocalServer server = new LocalServer()) {
            String content = "x".repeat(65536);
            AtomicInteger requests = new AtomicInteger();
            AtomicReference<String> range = new AtomicReference<>("");
            server.server.createContext("/payload", exchange -> {
                exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
                exchange.getResponseHeaders().set("ETag", "\"stable\"");
                if (requests.getAndIncrement() == 0) {
                    exchange.sendResponseHeaders(200, content.length());
                    exchange.getResponseBody().write(content.substring(0, 32768).getBytes(StandardCharsets.UTF_8));
                    exchange.close();
                } else {
                    range.set(Objects.requireNonNull(exchange.getRequestHeaders().getFirst("Range")));
                    assertEquals("\"stable\"", exchange.getRequestHeaders().getFirst("If-Range"));
                    exchange.getResponseHeaders().set("Content-Range", "bytes 32768-65535/65536");
                    send(exchange, 206, content.substring(32768));
                }
            });
            List<SaoInstallProgress> snapshots = new CopyOnWriteArrayList<>();
            List<SaoModDownloads.Transfer> results = new CopyOnWriteArrayList<>();
            try (SaoModDownloads downloads = downloader(server, List.of("/payload"), snapshots, results, 1)) {
                Path destination = temporary.resolve("mods/resumed.jar");
                downloads.downloadAll(Map.of(file("resumed", content), destination));
                assertEquals(content, Files.readString(destination));
            }
            assertEquals("bytes=32768-", range.get()); assertEquals(2, requests.get());
            assertEquals(65536, results.get(0).networkBytes());
            assertNoTemporaryFiles();
        }
    }

    /// Bulk staging never exceeds six active files and waits for all workers before returning.
    @Test void parallelismIsBoundedAndAllFilesAreDrained() throws Exception {
        AtomicInteger active = new AtomicInteger(), maximum = new AtomicInteger(), finished = new AtomicInteger();
        CountDownLatch six = new CountDownLatch(6);
        Map<SaoPackManifest.PackFile, Path> files = new LinkedHashMap<>();
        for (int i = 0; i < 12; i++) files.put(file("mod" + i, "jar"), temporary.resolve("mod" + i));
        SaoModDownloads.runBatch((file, target) -> {
            int count = active.incrementAndGet(); maximum.accumulateAndGet(count, Math::max); six.countDown();
            try { assertTrue(six.await(5, TimeUnit.SECONDS)); Thread.sleep(20); }
            finally { active.decrementAndGet(); finished.incrementAndGet(); }
        }, files);
        assertEquals(6, maximum.get()); assertEquals(12, finished.get()); assertEquals(0, active.get());
    }

    /// A failed replacement preserves an existing destination and cleanup completes before the exception escapes.
    @Test void failedDownloadPreservesExistingJar() throws Exception {
        try (LocalServer server = new LocalServer()) {
            server.server.createContext("/bad", exchange -> send(exchange, 200, "BAD"));
            Path destination = temporary.resolve("mods/a.jar"); Files.createDirectories(destination.getParent());
            Files.writeString(destination, "old-verified-content");
            try (SaoModDownloads downloads = downloader(server, List.of("/bad"), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), 0)) {
                assertThrows(IOException.class, () -> downloads.downloadAll(Map.of(file("a", "jar"), destination)));
            }
            assertEquals("old-verified-content", Files.readString(destination));
            assertNoTemporaryFiles();
        }
    }

    /// Shutdown interrupts in-flight workers and blocks later starts, without publishing incomplete files.
    @Test void closeRefusesNewTransfers() throws Exception {
        try (LocalServer server = new LocalServer()) {
            SaoModDownloads downloads = downloader(server, List.of("/unused"), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), 0);
            downloads.close();
            assertThrows(IOException.class, () -> downloads.downloadAll(Map.of(file("a", "jar"), temporary.resolve("mods/a.jar"))));
            assertFalse(Files.exists(temporary.resolve("mods/a.jar")));
        }
    }

    /// Converts immutable candidates to immutable URL strings for exact ordering assertions.
    private static @Unmodifiable List<String> urls(DownloadCandidates candidates) {
        return candidates.getCandidates().stream().map(DownloadCandidate::displayUrl).toList();
    }

    /// Builds a legitimate HTTPS index entry; only injected test candidate resolution uses loopback HTTP.
    private static SaoPackManifest.PackFile file(String name, String content) throws IOException {
        byte @Unmodifiable [] bytes = content.getBytes(StandardCharsets.UTF_8);
        return new SaoPackManifest.PackFile("mods/" + name + ".jar", SaoPackArchive.sha1(new ByteArrayInputStream(bytes)),
                bytes.length, null, List.of("https://cdn.modrinth.com/data/test/" + name + ".jar"));
    }

    /// Adds the strong Modrinth digest used by the signed pack in the local-drop integration tests.
    private static SaoPackManifest.PackFile strongFile(String name, String content) throws IOException {
        SaoPackManifest.PackFile base = file(name, content);
        byte @Unmodifiable [] bytes = content.getBytes(StandardCharsets.UTF_8);
        String sha512 = java.util.HexFormat.of().formatHex(org.jackhuang.hmcl.util.DigestUtils.getDigest("SHA-512").digest(bytes));
        return new SaoPackManifest.PackFile(base.path(), base.sha1(), base.size(), null, base.downloads(), sha512);
    }

    /// Substitutes the loopback route of each indexed dependency without changing its expected bytes.
    private static DownloadCandidates loopback(LocalServer server, List<String> urls, Duration readTimeout) {
        String suffix = urls.get(0).substring(urls.get(0).lastIndexOf('/'));
        return DownloadCandidates.of(List.of(new DownloadCandidate(
                WebURL.parse(server.url(suffix)), null, 0, Duration.ofSeconds(2), readTimeout)));
    }

    /// Uses the production transfer subclass with deterministic local candidates and bounded timeouts.
    private static SaoModDownloads downloader(LocalServer server, List<String> paths, List<SaoInstallProgress> snapshots,
                                               List<SaoModDownloads.Transfer> results, int retries) {
        return new SaoModDownloads(ignored -> DownloadCandidates.of(paths.stream().map(path -> new DownloadCandidate(
                WebURL.parse(server.url(path)), null, retries, Duration.ofSeconds(2), Duration.ofSeconds(2))).toList()),
                snapshots::add, results::add, Set.of("127.0.0.1"));
    }

    /// Ensures every private sibling and HMCL destination temporary has been removed.
    private void assertNoTemporaryFiles() throws IOException {
        try (var files = Files.walk(temporary)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part") || path.getFileName().toString().startsWith(".sao-download-")));
        }
    }

    /// Sends a fixed response and closes its exchange, including on empty redirects.
    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte @Unmodifiable [] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
        finally { exchange.close(); }
    }

    /// An ephemeral IPv4 loopback server with concurrent request handling and deterministic shutdown.
    @NotNullByDefault
    private static final class LocalServer implements AutoCloseable {
        /// Bound local server; never contacts an external address.
        private final HttpServer server;
        /// Request workers, shut down with their owning fixture.
        private final ExecutorService executor = Executors.newCachedThreadPool();
        /// Starts the fixture without creating a JavaFX toolkit or opening a window.
        private LocalServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor); server.start();
        }

        /// Returns an exact local endpoint using the ephemeral assigned port.
        private String url(String path) { return "http://127.0.0.1:" + server.getAddress().getPort() + path; }

        /// Stops the server and its worker threads.
        @Override public void close() { server.stop(0); executor.shutdownNow(); }
    }
}
