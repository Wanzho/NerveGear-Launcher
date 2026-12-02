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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/// Supplies exact dependencies for one authenticated install, without writing into the live mods directory.
@NotNullByDefault
final class SaoLocalModSupply {
    /// The instance's existing, content-addressed retry cache.
    private final Path instance;
    /// Retained even after a failed batch, until the next install takes ownership.
    private @Unmodifiable Map<String, Pending> pending = Map.of();

    /// Binds the cache to the instance, independently of where the player dropped files from.
    SaoLocalModSupply(Path instance) { this.instance = instance; }

    /// An authenticated and strongly hashed download request with a single network owner.
    @NotNullByDefault
    static final class Pending {
        /// Authoritative file identity and its optional signed quick-update SHA-256.
        final SaoPackManifest.PackFile file;
        /// For a signed quick update, the expected digest in the resulting inventory.
        private final @Nullable String sha256;
        /// True after the local file has been published into the cache.
        volatile boolean supplied;
        /// A completed request no longer needs cache writes from a repeated drop.
        private boolean complete;
        /// Cancels only this file's network requests, when they exist.
        private @Nullable Runnable stopTransfer;

        /// Captures exact identity before any local file can be considered for reuse.
        Pending(SaoPackManifest.PackFile file, @Nullable String sha256) {
            this.file = file;
            this.sha256 = sha256;
        }

        /// Verifies the strong digest against the trusted inventory along with the standard size and SHA-1 checks.
        boolean matches(Path path) throws IOException {
            return SaoPackFiles.matches(path, file) && (sha256 == null || sha256.equals(SaoUpdates.sha256(path)));
        }
    }

    /// Reserves the current requests and refuses ambiguous names and SHA-1-only full-pack entries.
    synchronized void begin(Collection<SaoPackManifest.PackFile> files, @Nullable String sha256) {
        Map<String, Pending> next = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (var file : files) {
            if (file.entry() != null || !file.path().startsWith("mods/") || file.sha512() == null && sha256 == null) continue;
            String name = name(Path.of(file.path()));
            if (!name.endsWith(".jar")) continue;
            if (next.putIfAbsent(name, new Pending(file, sha256)) != null) ambiguous.add(name);
        }
        ambiguous.forEach(next::remove);
        pending = Map.copyOf(next);
    }

    /// Stops advertising the previous request set when a new operation takes ownership.
    synchronized void clear() { pending = Map.of(); }

    /// Indicates whether a pack window can offer a supplemental drop.
    synchronized boolean available() { return !pending.isEmpty(); }

    /// Recognizes only named dependencies, leaving every other file on its original drop path.
    synchronized boolean accepts(List<Path> files) {
        return !files.isEmpty() && files.stream().allMatch(path -> pending.containsKey(name(path)));
    }

    /// Returns the exact current download slot to its owning worker.
    synchronized @Nullable Pending lookup(SaoPackManifest.PackFile file) {
        @Nullable Pending slot = pending.get(name(Path.of(file.path())));
        return slot != null && file.equals(slot.file) ? slot : null;
    }

    /// Associates the file's transfer cancellation with its slot.
    synchronized void transfer(Pending slot, Runnable stop) { slot.stopTransfer = stop; }

    /// Releases the transfer callback and records whether the download still needs to be supplied.
    synchronized void finish(Pending slot, boolean verified) {
        slot.stopTransfer = null;
        slot.complete = verified;
    }

    /// Copies a verified retry cache entry to this worker's own temporary file.
    boolean copy(Pending slot, Path destination) throws IOException {
        try {
            Path cached = cache(slot);
            if (!slot.matches(cached)) return false;
            copyExact(slot, cached, destination);
            return slot.matches(destination);
        } catch (IOException unavailable) {
            if (slot.supplied) throw unavailable;
            return false;
        }
    }

    /// Retains a verified quick-update download until the pack transaction commits.
    void retain(Pending slot, Path source) {
        try { store(slot, source, false); }
        catch (IOException failure) {
            org.jackhuang.hmcl.util.logging.Logger.LOG.warning("Could not retain a verified mod for a later retry", failure);
        }
    }

    /// Validates a dropped file off the UI thread and publishes it only if its original request still owns the slot.
    void supply(Path source) throws IOException {
        @Nullable Pending slot;
        synchronized (this) { slot = pending.get(name(source)); }
        if (slot == null) throw new IOException("当前清单没有待补齐的模组：" + source.getFileName());
        store(slot, source, true);
    }

    /// Stages bounded, validated bytes in the existing retry cache and wakes only the matching transfer.
    private void store(Pending slot, Path source, boolean dropped) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) != slot.file.size())
            throw mismatch(slot);
        boolean alreadySupplied;
        synchronized (this) { alreadySupplied = slot.complete || slot.supplied; }
        if (alreadySupplied) {
            if (dropped && !slot.matches(source)) throw mismatch(slot);
            return;
        }
        Path cached = cache(slot);
        Files.createDirectories(cached.getParent());
        Path staged = Files.createTempFile(cached.getParent(), ".sao-local-mod-", ".part");
        try {
            copyExact(slot, source, staged);
            if (!slot.matches(staged)) throw mismatch(slot);
            @Nullable Runnable stop;
            synchronized (this) {
                if (lookup(slot.file) != slot) throw new IOException("当前整合包下载已切换，请重试");
                if (slot.complete || slot.supplied) return;
                Files.move(staged, cache(slot), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                if (dropped) slot.supplied = true;
                stop = dropped ? slot.stopTransfer : null;
            }
            if (stop != null) CompletableFuture.runAsync(stop);
        } finally { Files.deleteIfExists(staged); }
    }

    /// Reuses the bounded pack copier and rejects redirected source files.
    private static void copyExact(Pending slot, Path source, Path destination) throws IOException {
        try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             var output = Files.newOutputStream(destination)) {
            SaoQuickUpdate.copy(input, output, slot.file.size());
        }
    }

    /// Resolves within the managed instance, rejecting symbolic links in the cache path.
    private Path cache(Pending slot) throws IOException {
        Path cache = instance.resolve(SaoPackInstaller.DOWNLOAD_CACHE);
        if (Files.isSymbolicLink(instance)) throw new IOException("游戏目录是链接，无法补齐模组");
        return SaoPackFiles.resolve(cache, slot.file.sha1());
    }

    /// Describes the failed check without printing private paths.
    private static IOException mismatch(Pending slot) {
        return new IOException("本地模组未通过版本校验：" + Path.of(slot.file.path()).getFileName());
    }

    /// Preserves Windows filename matching without trusting a name as evidence of identity.
    private static String name(Path path) {
        @Nullable Path basename = path.getFileName();
        return basename == null ? "" : basename.toString().toLowerCase(Locale.ROOT);
    }
}
