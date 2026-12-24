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

import org.jetbrains.annotations.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

/// Exercises the actual archive contents, source allowlist and credential/identity redaction with synthetic secrets.
@NotNullByDefault
class SaoExtrasFeedbackTest {
    /// All diagnostics and outputs live beneath this disposable root.
    @TempDir Path temporary;
    /// Synthetic diagnostic text covers authentication spellings used by launcher, Java and Minecraft.
    private static final String PRIVATE = "password=PASS_SENTINEL\naccess_token=TOKEN_SENTINEL\nlaunch-ticket=TICKET_SENTINEL\n"
            + "Authorization: Bearer BEARER_SENTINEL\nCookie: COOKIE_SENTINEL\n/login LOGIN_SENTINEL\n"
            + "{\"refreshToken\":\n\"MULTILINE_SENTINEL\"}\nmail=a.person@example.org\n"
            + "remote=192.168.5.7:25565 ipv6=[2001:db8::1] mapped=::ffff:10.0.0.1 zone=fe80::abcd%en0\n"
            + "home=/Users/FixtureUser/game name=FixtureUser\n"
            + "C:\\Users\\FixtureUser\\game C:\\\\Users\\\\FixtureUser\\\\game\n"
            + "-----BEGIN PRIVATE KEY-----\nPEM_SENTINEL\n-----END PRIVATE KEY-----\n"
            + "jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJmaXh0dXJlIn0.signature\n";

    /// Every decoded entry is checked for secrets, IPs, mailboxes and home identity; account files are excluded.
    @Test void completeZipIsScrubbedAndSourceFilesAreUntouched() throws Exception {
        Path instance = temporary.resolve("instance"), root = temporary.resolve("launcher"), downloads = temporary.resolve("Downloads");
        Files.createDirectories(root); Files.createDirectories(instance.resolve("logs")); Files.createDirectories(instance.resolve("crash-reports"));
        Files.createDirectories(instance.resolve("mods"));
        for (String file : List.of("logs/latest.log", "logs/debug.log", "options.txt", "hs_err_pid123.log")) Files.writeString(instance.resolve(file), PRIVATE + "ordinary-setting:keep\n");
        for (int i = 1; i <= 5; i++) {
            Path file = instance.resolve("crash-reports/crash-" + i + ".txt"); Files.writeString(file, PRIVATE + "crash-ordinal=" + i);
            Files.setLastModifiedTime(file, FileTime.fromMillis(i * 1000L));
        }
        Files.writeString(instance.resolve("accounts.json"), "ACCOUNT_FILE_SENTINEL");
        Files.writeString(instance.resolve("logs/not-on-allowlist.log"), "UNSELECTED_LOG_SENTINEL");
        Files.writeString(root.resolve("launcher-settings.json"), "PREFERENCES_SENTINEL");
        Files.writeString(instance.resolve("mods/fixture.jar"), "jar fixture");
        Path launcher = root.resolve("hmcl.log"); Files.writeString(launcher, PRIVATE + "launcher ordinary text");
        var builder = new SaoFeedbackZip(root, instance, downloads, new SaoFeedbackSanitizer("/Users/FixtureUser", "FixtureUser"));
        var result = builder.build("OS: FixtureOS\nCPU: FixtureCPU\nGPU: FixtureGPU\nRAM: 16 GiB\nJava: 17\nlauncher: 0.1\npack: 0.8\n" + PRIVATE, List.of(launcher), List.of(PRIVATE));
        assertEquals(Files.size(result.path()), result.size()); assertEquals(downloads, result.path().getParent());
        Map<String, String> entries = unzip(result.path());
        assertTrue(entries.keySet().containsAll(List.of("system-summary.txt", "mods-sha1.txt", "logs/latest.log", "logs/debug.log", "options.txt", "captured-game.log", "launcher/launcher-1.log", "hs_err/hs_err-1.log")));
        assertEquals(5, entries.keySet().stream().filter(key -> key.startsWith("crash-reports/")).count());
        assertTrue(entries.values().stream().anyMatch(text -> text.contains("crash-ordinal=5")));
        assertTrue(entries.values().stream().anyMatch(text -> text.contains("crash-ordinal=1")));
        for (String text : entries.values()) {
            for (String secret : List.of("PASS_SENTINEL", "TOKEN_SENTINEL", "TICKET_SENTINEL", "BEARER_SENTINEL", "COOKIE_SENTINEL", "LOGIN_SENTINEL", "MULTILINE_SENTINEL", "PEM_SENTINEL",
                    "a.person@example.org", "192.168.5.7", "2001:db8", "10.0.0.1", "fe80::", "FixtureUser", "/Users/", "ACCOUNT_FILE_SENTINEL", "UNSELECTED_LOG_SENTINEL", "PREFERENCES_SENTINEL", "eyJhbGci"))
                assertFalse(text.contains(secret), secret + " leaked in " + text);
        }
        assertTrue(entries.get("system-summary.txt").contains("FixtureCPU"));
        assertTrue(entries.get("options.txt").contains("ordinary-setting:keep"));
        try (InputStream input = Files.newInputStream(instance.resolve("mods/fixture.jar"))) {
            assertTrue(entries.get("mods-sha1.txt").contains(SaoPackArchive.sha1(input) + "  fixture.jar"));
        }
        assertEquals(PRIVATE + "ordinary-setting:keep\n", Files.readString(instance.resolve("logs/latest.log")));
        try (var files = Files.list(downloads)) { assertEquals(List.of(result.path()), files.toList()); }
    }

    /// Both storage roots and the installed inventory are included while credential files and command tokens are excluded.
    @Test void oneClickIncludesBothRootsAndInventory() throws Exception {
        Path local = temporary.resolve("local"), roaming = temporary.resolve("roaming"), game = temporary.resolve("game");
        Files.createDirectories(local.resolve("logs")); Files.createDirectories(roaming.resolve("logs")); Files.createDirectories(game);
        Files.writeString(local.resolve("logs/a.log"), "local diagnostic\n--accessToken LOCAL_SECRET\n");
        Files.writeString(roaming.resolve("logs/b.log"), "roaming diagnostic\n--accessToken ROAM_SECRET\n");
        Files.writeString(local.resolve("user-accounts.json"), "ACCOUNT_SECRET");
        Files.writeString(game.resolve(".sao-launch-ticket.json"), "TICKET_SECRET");
        String hash = "a".repeat(40);
        Files.writeString(game.resolve(SaoPackInstaller.RECEIPT), """
                {
                  "version": "0.8.2.1",
                  "password": "RECEIPT_SECRET",
                  "files": [{
                    "path": "config/password-rules.toml",
                    "entry": "overrides/config/password-rules.toml",
                    "sha1": "%s",
                    "downloads": ["https://example.org/payload.jar?key=QUERY_SECRET"]
                  }]
                }
                """.formatted(hash));
        var zip = new SaoFeedbackZip(local, game, temporary.resolve("Desktop"), new SaoFeedbackSanitizer("", ""), List.of(local, roaming))
                .build("Launcher: 0.1.3\nInstalled pack: 0.8.2.1", List.of(), List.of());
        Map<String, String> entries = unzip(zip.path());
        assertTrue(zip.path().getFileName().toString().startsWith("NerveGear日志-"));
        assertTrue(entries.keySet().containsAll(List.of("info.txt", "pack/installed-inventory.json", "data-1/logs/launcher-1.log", "data-2/logs/launcher-1.log")));
        String all = entries.toString();
        for (String secret : List.of("LOCAL_SECRET", "ROAM_SECRET", "ACCOUNT_SECRET", "TICKET_SECRET",
                "RECEIPT_SECRET", "QUERY_SECRET", "user-accounts", ".sao-launch-ticket", "--accessToken")) assertFalse(all.contains(secret));
        var receipt = com.google.gson.JsonParser.parseString(entries.get("pack/installed-inventory.json")).getAsJsonObject();
        var file = receipt.getAsJsonArray("files").get(0).getAsJsonObject();
        assertEquals("0.8.2.1", receipt.get("version").getAsString());
        assertTrue(entries.get("system-summary.txt").contains("Installed pack: 0.8.2.1"));
        assertEquals("config/password-rules.toml", file.get("path").getAsString());
        assertEquals(hash, file.get("sha1").getAsString());
        assertEquals("https://example.org/payload.jar", file.getAsJsonArray("downloads").get(0).getAsString());
    }

    /// Support exports preserve diagnostic clocks, reports and bounded account stages beside real redactions.
    @Test void clockedTransportDiagnosticsSurviveArchiveExport() throws Exception {
        Path launcher = temporary.resolve("launcher.log");
        List<String> diagnostics = List.of(
                "[07:57:02.893] [main/INFO] Ordinary report from 2001:db8::1",
                "[07:57:03] [@.sao.SaoLoginSteps.elapsed/INFO] Sign-in timing step=microsoft-session elapsedMs=301",
                "[07:57:04] [@.sao.SaoLoginSteps.timed/WARNING] Sign-in failure step=microsoft-refresh kind=request-timeout",
                "[07:57:05] [@.sao.SaoAccountClient.request/WARNING] ARGUS HTTP failure: step=launch-ticket status=503",
                "[07:57:06] [@.sao.SaoAccountClient.request/WARNING] ARGUS transport failure: step=session-refresh kind=dns",
                "[07:57:07] [@.sao.SaoLoginSteps.elapsed/INFO] Sign-in timing step=microsoft-session elapsedMs=3 password=KEEP_PRIVATE");
        Files.write(launcher, diagnostics);
        var builder = new SaoFeedbackZip(temporary, temporary.resolve("instance"), temporary.resolve("Downloads"),
                new SaoFeedbackSanitizer("", ""));
        Map<String, String> entries = unzip(builder.build("fixture", List.of(launcher), List.of("")).path());
        String report = entries.get("launcher/launcher-1.log");
        assertTrue(report.contains("[07:57:02.893] [main/INFO] Ordinary report from [IP omitted]"));
        for (String diagnostic : diagnostics.subList(1, 5)) assertTrue(report.contains(diagnostic));
        assertTrue(report.contains("[07:57:07] [authentication data omitted]"));
        assertFalse(report.contains("KEEP_PRIVATE"));
        assertFalse(entries.containsKey("captured-game.log"));
        assertTrue(entries.get("export-notes.txt").contains("启动器未捕获到游戏进程输出"));
    }

    /// A packaged game agent writes its own records, which are exported after that JVM exits.
    @Test void reopenedLauncherExportsGameConnectionHistory() throws Exception {
        Path instance = temporary.resolve("instance");
        Files.createDirectories(instance.resolve("logs"));
        Files.writeString(instance.resolve("logs/latest.log"), "Minecraft game log");
        Files.writeString(instance.resolve(SaoArgusGameLog.CURRENT),
                "ARGUS game TCP connection failed: ConnectException\npassword=GAME_PRIVATE\n" + "x\n".repeat(32768));
        Path agent = temporary.resolve("agent.jar");
        try (InputStream resource = Objects.requireNonNull(getClass().getResourceAsStream("/assets/sao/auth/argus-game-dns.jar"))) {
            Files.copy(resource, agent);
        }
        String javaName = org.jackhuang.hmcl.util.platform.OperatingSystem.CURRENT_OS
                == org.jackhuang.hmcl.util.platform.OperatingSystem.WINDOWS ? "java.exe" : "java";
        Path javaBinary = Path.of(System.getProperty("java.home"), "bin", javaName);
        Process game = new ProcessBuilder(javaBinary.toString(), "-javaagent:" + agent, "-version")
                .directory(instance.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(game.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(0, game.exitValue());
        } finally {
            game.destroyForcibly();
        }

        var newLauncher = new SaoGameLogs(instance);
        newLauncher.loadPrevious();
        assertEquals(List.of("Minecraft game log"), newLauncher.snapshot());
        var builder = new SaoFeedbackZip(temporary, instance, temporary.resolve("Downloads"),
                new SaoFeedbackSanitizer("", ""));
        Map<String, String> entries = unzip(builder.build("fixture", List.of(), newLauncher.capturedSnapshot()).path());
        assertFalse(entries.containsKey("captured-game.log"));
        assertEquals("Minecraft game log", entries.get("logs/latest.log").stripTrailing());
        String current = entries.get(SaoArgusGameLog.CURRENT);
        assertTrue(current.contains("[pid=" + game.pid() + "] ARGUS game connection recovery initialized"));
        assertDoesNotThrow(() -> java.time.OffsetDateTime.parse(current.substring(1, current.indexOf(']'))));
        String previous = entries.get(SaoArgusGameLog.PREVIOUS);
        assertTrue(previous.contains("ARGUS game TCP connection failed: ConnectException"));
        assertFalse(previous.contains("GAME_PRIVATE"));
        newLauncher.append("fresh stderr");
        assertEquals(List.of("fresh stderr"), newLauncher.capturedSnapshot());
    }

    /// Windows paths, uppercase identities, masked mail and sensitive lines are also removed from live log display.
    @Test void sanitizationHandlesWindowsAndLegacyLogExport() {
        var sanitizer = new SaoFeedbackSanitizer("C:\\Users\\FixtureUser", "FixtureUser");
        String output = sanitizer.scrub(PRIVATE + "C:\\Users\\FIXTUREUSER\\x\nC:\\\\Users\\\\FixtureUser\\\\x\nmasked=a***@example.org");
        assertFalse(output.toLowerCase(Locale.ROOT).contains("fixtureuser"));
        assertFalse(output.contains("@example.org")); assertFalse(output.contains("C:\\Users"));
        assertEquals("[authentication data omitted]", SaoGameLogs.sanitize("{\"launchTicket\":\"private\"}"));
        assertFalse(SaoGameLogs.sanitize("mail=a@example.org server=127.0.0.1").contains("a@example.org"));
    }

    /// Multiline credential objects and callback boundaries cannot leave unlabeled secret values in the captured ring.
    @Test void streamingAndNestedCredentialsArePrivate() {
        String privateObject = "password: {\n  value: NESTED_SENTINEL\n  nested: [\n    ARRAY_SENTINEL\n  ]\n}\npublic: keep";
        var sanitizer = new SaoFeedbackSanitizer("", "");
        assertFalse(sanitizer.scrub(privateObject).contains("NESTED_SENTINEL"));
        assertFalse(sanitizer.scrub(privateObject).contains("ARRAY_SENTINEL"));
        var logs = new SaoGameLogs(temporary);
        logs.append("accessToken:"); logs.append("STREAM_TOKEN_SENTINEL"); logs.append("public line");
        logs.append("password:"); logs.append("{"); logs.append("nested: STREAM_OBJECT_SENTINEL"); logs.append("}");
        assertFalse(String.join("\n", logs.snapshot()).contains("STREAM_TOKEN_SENTINEL"));
        assertFalse(String.join("\n", logs.snapshot()).contains("STREAM_OBJECT_SENTINEL"));
        assertTrue(logs.snapshot().contains("public line"));
        logs.append("--accessToken"); logs.append("SEPARATE_ARG_SENTINEL"); logs.append("public after argument");
        assertFalse(String.join("\n", logs.snapshot()).contains("SEPARATE_ARG_SENTINEL"));
        assertTrue(logs.snapshot().contains("public after argument"));
        logs.append("password:"); logs.clear(); logs.append("new run public line");
        assertEquals(List.of("new run public line"), logs.snapshot());
        assertEquals("[authentication data omitted]", SaoGameLogs.sanitize("AWS_ACCESS_KEY_ID=API_KEY_SENTINEL"));
        assertFalse(SaoGameLogs.sanitize("MICROSOFT_AUTH_ID=APP_ID_SENTINEL").contains("APP_ID_SENTINEL"));
    }

    /// JSON/URL escaping cannot conceal credential labels, emails, IPs or the home path from the privacy filter.
    @Test void escapedSensitiveDiagnosticsArePrivate() {
        var sanitizer = new SaoFeedbackSanitizer("/Users/FixtureUser", "FixtureUser");
        String unicode = "\\" + "u0070assword=UNICODE_SECRET";
        String text = sanitizer.scrub(unicode + "\n%70assword=PERCENT_SECRET\n%2570assword=DOUBLE_SECRET\n"
                + "email=a%40example.org ip=%31%32%37.0.0.1 home=%2FUsers%2FFixtureUser\n");
        assertFalse(text.contains("UNICODE_SECRET")); assertFalse(text.contains("PERCENT_SECRET")); assertFalse(text.contains("DOUBLE_SECRET"));
        assertFalse(text.contains("a@example.org")); assertFalse(text.contains("a%40example.org"));
        assertFalse(text.contains("127.0.0.1")); assertFalse(text.contains("FixtureUser"));
    }

    /// An oversized crash report falls back to HMCL analysis of captured output instead of losing the crash card.
    @Test void crashCardSurvivesUnreadableReport() throws Exception {
        Files.createDirectories(temporary.resolve("crash-reports"));
        Files.writeString(temporary.resolve("crash-reports/crash-huge.txt"), "x".repeat(4 * 1024 * 1024 + 1));
        var logs = new SaoGameLogs(temporary); logs.append("java.lang.OutOfMemoryError: Java heap space");
        SaoData.@Nullable Crash crash = logs.analyze(true, 0); assertNotNull(crash); assertFalse(crash.reason().isBlank());
    }

    /// A symlinked permitted source refuses export without leaving any partial ZIP.
    @Test void rejectsSymlinkedSourcesAndCleansTemporaryOutput() throws Exception {
        Path instance = temporary.resolve("instance"), downloads = temporary.resolve("Downloads"); Files.createDirectories(instance.resolve("logs"));
        Path secret = temporary.resolve("private.txt"); Files.writeString(secret, "PRIVATE_FILE_SENTINEL");
        Files.createSymbolicLink(instance.resolve("logs/latest.log"), secret);
        var builder = new SaoFeedbackZip(temporary, instance, downloads, new SaoFeedbackSanitizer("", ""));
        assertThrows(IOException.class, () -> builder.build("system", List.of(), List.of()));
        try (var files = Files.list(downloads)) { assertEquals(0, files.count()); }
    }

    /// Both HMCL XZ and gzip launcher logs are decoded before redaction, never copied as opaque secret-bearing bytes.
    @Test void compressedLauncherLogsAreScrubbed() throws Exception {
        Path gzip = temporary.resolve("launcher.log.gz"), xz = temporary.resolve("previous.log.xz");
        try (var output = new GZIPOutputStream(Files.newOutputStream(gzip))) { output.write((PRIVATE + "safe gzip").getBytes(StandardCharsets.UTF_8)); }
        try (var output = new org.tukaani.xz.XZOutputStream(Files.newOutputStream(xz), new org.tukaani.xz.LZMA2Options())) {
            output.write((PRIVATE + "safe xz").getBytes(StandardCharsets.UTF_8));
        }
        var builder = new SaoFeedbackZip(temporary, temporary.resolve("instance"), temporary.resolve("Downloads"), new SaoFeedbackSanitizer("/Users/FixtureUser", "FixtureUser"));
        Map<String, String> entries = unzip(builder.build("system", List.of(gzip, xz), List.of()).path());
        assertTrue(entries.get("launcher/launcher-1.log").contains("safe gzip"));
        assertTrue(entries.get("launcher/launcher-2.log").contains("safe xz"));
        assertFalse(entries.get("launcher/launcher-1.log").contains("PASS_SENTINEL"));
        assertFalse(entries.get("launcher/launcher-2.log").contains("TOKEN_SENTINEL"));
    }

    /// Empty installations still produce a valid useful artifact, with no manufactured crash/log files.
    @Test void missingSourcesProduceMinimalValidZip() throws Exception {
        Path instance = temporary.resolve("instance"), downloads = temporary.resolve("Downloads");
        var builder = new SaoFeedbackZip(temporary, instance, downloads, new SaoFeedbackSanitizer("", ""));
        var entries = unzip(builder.build("OS: fixture", List.of(), List.of()).path());
        assertEquals(Set.of("system-summary.txt", "info.txt", "mods-sha1.txt", "export-notes.txt"), entries.keySet());
    }

    /// Hash values are generated public identities, not OS usernames even when both happen to share hex characters.
    @Test void usernameRedactionDoesNotCorruptModHashes() throws Exception {
        Path instance = temporary.resolve("instance"); Files.createDirectories(instance.resolve("mods"));
        Path mod = instance.resolve("mods/a-private.jar"); Files.writeString(mod, "fixture jar");
        String hash;
        try (InputStream input = Files.newInputStream(mod)) { hash = SaoPackArchive.sha1(input); }
        String name = hash.substring(0, 1);
        var builder = new SaoFeedbackZip(temporary, instance, temporary.resolve("Downloads"), new SaoFeedbackSanitizer("", name));
        String inventory = unzip(builder.build("system", List.of(), List.of()).path()).get("mods-sha1.txt");
        assertTrue(inventory.contains(hash + "  "));
    }

    /// Reads the actual saved archive rather than trusting export completion or a proposed file list.
    private static Map<String, String> unzip(Path file) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                try (InputStream input = zip.getInputStream(entry)) { result.put(entry.getName(), new String(input.readAllBytes(), StandardCharsets.UTF_8)); }
            }
        }
        return result;
    }

    /// Redaction also covers nested failures and a long plain segment before a mailbox.
    @Test void privateFieldsAndLongOutput() throws Exception {
        var scrubber = new SaoFeedbackSanitizer("", "");
        String plain = "z".repeat(16000);
        assertEquals(plain, scrubber.publicText(plain));
        assertFalse(scrubber.publicText(plain + "@example.invalid").contains("example.invalid"));
        for (String line : List.of("[CHAT] hiddenContent", "C:\\Users\\EXAMPL~1\\hiddenContent",
                "code=hiddenContent", "XBL3.0 x=hiddenContent", "ARGUS-hiddenContent"))
            assertFalse(scrubber.scrub(line).contains("hiddenContent"));
        String marker = UUID.randomUUID().toString();
        org.jackhuang.hmcl.util.logging.Logger.registerAccessToken(marker);
        var failure = new IOException("offline", new IOException(marker));
        failure.addSuppressed(new IOException(marker));
        String trace = org.jackhuang.hmcl.util.logging.Logger.safeTrace(failure);
        assertFalse(trace.contains(marker));
        assertTrue(trace.contains("offline"));
    }
}
