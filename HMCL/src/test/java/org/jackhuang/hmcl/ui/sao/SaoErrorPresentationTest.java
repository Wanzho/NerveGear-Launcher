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
package org.jackhuang.hmcl.ui.sao;

import org.jackhuang.hmcl.sao.SaoAccountException;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.file.AccessDeniedException;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

/// Checks the player-facing text and technical preview independently of JavaFX.
@NotNullByDefault
class SaoErrorPresentationTest {
    /// An older account service requires a server update, even when the session remains valid.
    @Test
    void unsupportedGameTokenExplainsServerUpdate() {
        var message = SaoErrorPresentation.describe("Link Start 失败：账号服务暂不支持游戏凭证，请等待服务更新后重试");
        assertEquals("账号服务暂不支持游戏凭证", message.summary());
        assertEquals("请等待服务更新后重试。", message.action());
    }

    /// A large batch presents the failure count and recovery action without leaking raw request text into the UI summary.
    @Test
    void downloadTimeout() {
        var message = SaoErrorPresentation.describe("本地整合包导入失败: 模组下载失败 6/169\n"
                + "mods/example.jar [hosts tried: cdn.modrinth.com] DownloadException: Read timed out\n"
                + "Authorization: Bearer example-value");
        assertTrue(message.summary().contains("169 个模组文件中有 6 个未能下载"));
        assertTrue(message.action().contains("超时"));
        assertTrue(message.action().contains("再次导入同一个整合包"));
        assertTrue(message.action().contains("复用"));
        assertFalse(message.inline().contains("DownloadException"));
        assertTrue(message.details().contains("mods/example.jar"));
        assertFalse(message.details().contains("example-value"));
    }

    /// Distinct failures in the installer point to different recovery steps.
    @Test
    void installationRecovery() {
        var disk = SaoErrorPresentation.describe("D 盘空间不够，还需要 5.1 GB");
        assertEquals("磁盘可用空间不足", disk.summary());
        assertTrue(disk.action().contains("5.1 GB"));
        assertEquals("文件未通过校验", SaoErrorPresentation.describe("Pack checksum mismatch: mods/example.jar").summary());
        assertEquals("未找到兼容的 Java 17", SaoErrorPresentation.describe("This pack requires a compatible Java 17 runtime").summary());
        assertEquals("无法确认后台游戏是否已退出", SaoErrorPresentation.describe("操作未执行: 无法检查后台游戏进程(CIM 退出码 -1)").summary());
        assertTrue(SaoErrorPresentation.isNotice("已导入本地整合包，可使用离线单人启动"));
    }

    /// A certificate failure can suggest checking device time without asserting measured clock skew.
    @Test
    void tlsAndMeasuredClockSkewHaveDistinctMessages() {
        var tls = SaoErrorPresentation.describe("Link Start 失败：无法与ARGUS 账号服务建立安全连接。请检查系统时间后重试。");
        assertTrue(tls.inline().contains("安全连接"));
        var time = SaoErrorPresentation.describe("设备时间与服务器相差 6 分钟。请在系统设置中启用自动设置时间，同步后重试。");
        assertTrue(time.inline().contains("时间不一致"));
    }

    /// Typed errors can be translated without presenting an exception class, path or hostname in the player message.
    @Test
    void typedFailuresAndUnknownCause() {
        var dns = SaoErrorPresentation.describe("无法完成登录", new CompletionException(new UnknownHostException("internal.example")));
        assertTrue(dns.inline().contains("无法解析服务地址"));
        assertFalse(dns.inline().contains("internal.example"));
        var permissions = SaoErrorPresentation.describe("无法导出存档", new AccessDeniedException("/unavailable"));
        assertTrue(permissions.action().contains("读写权限"));
        var fallback = SaoErrorPresentation.describe("无法导出存档", new IOException("Unclassified exception"));
        assertEquals("无法导出存档", fallback.summary());
        assertTrue(fallback.action().contains("导出日志"));
        assertEquals("Unclassified exception", fallback.details());
        var account = SaoErrorPresentation.describe("无法完成登录", new SaoAccountException("请先验证邮箱", "needVerify"));
        assertEquals("请先验证邮箱", account.summary());
    }
}
