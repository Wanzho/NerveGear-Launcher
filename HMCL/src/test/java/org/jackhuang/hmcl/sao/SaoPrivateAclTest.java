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
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/// Platform-independent ACL planning contracts; these do not claim Windows native runtime validation.
@NotNullByDefault
class SaoPrivateAclTest {
    /// Disposable plan root; no existing launcher or game directory is accessed.
    @TempDir Path temporary;
    /// The complete controlled ancestor chain excludes the user-home/system parent and is immutable.
    @Test void planContainsOnlyControlledAncestors() throws Exception {
        Path root = temporary.resolve("launcher"), instance = root.resolve("minecraft/versions/oath");
        @Unmodifiable List<Path> plan = SaoWindowsPrivatePaths.plan(root,instance);
        assertEquals(List.of(root,root.resolve("minecraft"),root.resolve("minecraft/versions"),instance),plan);
        assertThrows(UnsupportedOperationException.class,() -> plan.add(temporary));
        assertEquals(List.of(root),SaoWindowsPrivatePaths.plan(root,root));
        assertThrows(java.io.IOException.class,() -> SaoWindowsPrivatePaths.plan(root,temporary.resolve("outside")));
        assertThrows(java.io.IOException.class,() -> SaoWindowsPrivatePaths.plan(root,root.resolve("../outside")));
    }

    /// Production splits per-user account storage from the data root that holds the instance; tickets plan from the latter.
    @Test void ticketRootOwnsInstanceWithSplitRoots() throws Exception {
        Path user = temporary.resolve("AppData/.sao-oath-launcher"), data = temporary.resolve("Games/.sao-oath-launcher");
        Path instance = data.resolve("minecraft/versions/sao-oath");
        assertThrows(java.io.IOException.class,() -> SaoWindowsPrivatePaths.plan(user,instance));
        java.net.URI none = java.net.URI.create("http://127.0.0.1:1/");
        try (var accounts = new SaoOathAccounts(user,data,() -> none,() -> "zh_cn",new SaoOathCredentialStore(user,false),
                () -> { throw new AssertionError("Microsoft must not open"); },none,account -> { throw new AssertionError("Game must not start"); },message -> {})) {
            assertEquals(data,accounts.ticketRoot());
            assertEquals(instance,SaoWindowsPrivatePaths.plan(accounts.ticketRoot(),instance).get(3));
        }
    }

        /// A PC clock a few minutes off still gets its launch ticket written; a ticket days out of range is refused.
    @Test void ticketToleratesClockSkew() throws Exception {
        java.nio.file.Path instance = java.nio.file.Files.createDirectories(temporary.resolve("skew"));
        try (SaoOathLaunchTicket ignored = new SaoOathLaunchTicket(instance, "http://127.0.0.1/", "a".repeat(32), "localhost",
                reply(System.currentTimeMillis() - 300_000))) {
            assertTrue(java.nio.file.Files.exists(instance.resolve(SaoOathLaunchTicket.FILE_NAME)));
        }
        assertThrows(SaoAccountException.class, () -> new SaoOathLaunchTicket(instance, "http://127.0.0.1/", "a".repeat(32), "localhost",
                reply(System.currentTimeMillis() - 2 * SaoOathLaunchTicket.MAX_CLOCK_SKEW)));
    }

    /// Minimal server reply for a ticket fixture; the ticket value is synthetic.
    private static com.google.gson.JsonObject reply(long expiry) {
        com.google.gson.JsonObject reply = new com.google.gson.JsonObject();
        reply.addProperty("launchTicket", "T".repeat(43)); reply.addProperty("expiresAtMillis", expiry); reply.addProperty("id", "a".repeat(32));
        return reply;
    }

        /// Only authorization failures end the session; a network drop or server error keeps the player signed in.
    @Test void transientAccountFailuresKeepTheSession() {
        assertTrue(SaoOathAccounts.transientFailure(new SaoAccountException("连接账号服务器失败", "network")));
        assertTrue(SaoOathAccounts.transientFailure(new SaoAccountException("账号服务暂不可用，请稍后重试", "unavailable")));
        assertFalse(SaoOathAccounts.transientFailure(new SaoAccountException("登录已失效，请重新登录", "invalidCredentials")));
        assertFalse(SaoOathAccounts.transientFailure(new IllegalStateException("x")));
    }

        /// D:P removes inheritance and the single full-control ACE belongs only to the current token SID.
    @Test void protectedDaclHasExactlyOneOwnerGrant() {
        String sid = "S-1-5-21-11-22-33-1001";
        assertEquals("D:P(A;OICI;FA;;;" + sid + ")",SaoWindowsPrivatePaths.descriptor(sid,true));
        assertEquals("D:P(A;;FA;;;" + sid + ")",SaoWindowsPrivatePaths.descriptor(sid,false));
        assertEquals(0x80000004,SaoWindowsPrivatePaths.PROTECTED_DACL);
        assertFalse(SaoWindowsPrivatePaths.descriptor(sid,true).contains(";;;SY"));
        assertFalse(SaoWindowsPrivatePaths.descriptor(sid,true).contains(";;;BA"));
        assertThrows(IllegalArgumentException.class,() -> SaoWindowsPrivatePaths.descriptor("injected)ACE",true));
    }

    /// Older dedicated-server floor text cannot leak back into launcher friend status.
    @Test void gamePresenceHasNoFloor() {
        assertEquals("誓约",SaoFriends.location(SaoData.Presence.GAME,"第 7 层"));
        assertEquals("誓约",SaoFriends.location(SaoData.Presence.GAME,"誓约"));
        assertEquals("单人游戏",SaoFriends.location(SaoData.Presence.GAME,"单人游戏"));
        assertEquals("",SaoFriends.location(SaoData.Presence.OFFLINE,"第 7 层"));
    }


    /// A skewed wall clock never extends the issuer's advertised lifetime.
    @Test void ticketUsesOneBoundedDeadline() throws Exception {
        long start=System.currentTimeMillis();
        var document=reply(start+900_000);
        document.addProperty("expiresIn", 30);
        try (var proof=new SaoOathLaunchTicket(temporary,"http://127.0.0.1/","a".repeat(32),"localhost",document)) {
            long end=System.currentTimeMillis();
            long written=com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(
                    temporary.resolve(SaoOathLaunchTicket.FILE_NAME))).getAsJsonObject().get("expiresAtMillis").getAsLong();
            assertEquals(proof.expiresAt(),written);
            assertTrue(start+30_000<=written && written<=end+30_000);
        }
        for (String invalid : List.of("0","601","1.5","1e2","null","true","\"30\"")) {
            document.add("expiresIn",com.google.gson.JsonParser.parseString(invalid));
            assertThrows(SaoAccountException.class,()->new SaoOathLaunchTicket(temporary,"http://127.0.0.1/","a".repeat(32),"localhost",document));
            assertTrue(java.nio.file.Files.notExists(temporary.resolve(SaoOathLaunchTicket.FILE_NAME)));
        }
    }

    /// No access to the system keychain. Use only the portable store in this private test root.
    @Test void privateFallbackRejectsBroadAccessAndHonorsLogout() throws Exception {
        var store=new SaoOathCredentialStore(temporary,false);
        var password=java.util.UUID.randomUUID().toString().toCharArray();
        try {
            store.write("Fixture",password);
            Path directory=temporary.resolve("oath-private"), file=directory.resolve("credential.bin");
            var loaded=java.util.Objects.requireNonNull(store.read());
            try {
                assertTrue(java.util.Arrays.equals(password,loaded.password()));
                assertTrue("Credential[redacted]".equals(loaded.toString()));
            }
            finally { java.util.Arrays.fill(loaded.password(),(char)0); }
            if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix")) {
                var mask=java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
                assertEquals(mask,java.nio.file.Files.getPosixFilePermissions(file));
                java.nio.file.Files.setPosixFilePermissions(file,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"));
                assertThrows(java.io.IOException.class,store::read);
                java.nio.file.Files.setPosixFilePermissions(file,mask);
            }
            java.nio.file.Files.createFile(directory.resolve("signed-out"));
            assertNull(new SaoOathCredentialStore(temporary,false).read());
            store.delete();
            assertTrue(java.nio.file.Files.notExists(file));
            assertNull(store.read());
        } finally { java.util.Arrays.fill(password,(char)0); }
    }

    /// An older cleanup must never remove the next handoff even when the two files have equal lengths.
    @Test void oldCleanupLeavesReplacementAlone() throws Exception {
        var before=reply(System.currentTimeMillis()+60_000);
        var after=before.deepCopy();
        after.addProperty("launchTicket","R".repeat(43));
        try (var old=new SaoOathLaunchTicket(temporary,"http://127.0.0.1/","a".repeat(32),"localhost",before);
             var current=new SaoOathLaunchTicket(temporary,"http://127.0.0.1/","a".repeat(32),"localhost",after)) {
            old.close();
            assertTrue(current.unclaimed());
        }
        assertTrue(java.nio.file.Files.notExists(temporary.resolve(SaoOathLaunchTicket.FILE_NAME)));
    }
}
