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
import org.jackhuang.hmcl.sao.SaoLauncherService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/// Translates launcher failures for players while retaining sanitized support information.
@NotNullByDefault
final class SaoErrorPresentation {
    /// Attempts reported as failed/total by the mod downloader.
    private static final Pattern MOD_FAILURES = Pattern.compile("模组下载失败\\s+(\\d{1,5})\\s*/\\s*(\\d{1,5})");
    /// Disk shortage reported in gigabytes by the installer or game-location check.
    private static final Pattern SPACE_NEEDED = Pattern.compile("(?:还需要|还差)\\s+(\\d+(?:\\.\\d+)?)\\s+GB");
    /// Restricts the size of the in-window diagnostic preview.
    private static final int DETAIL_LIMIT = 32_768;
    /// The operation name used for errors during log export.
    static final String LOG_EXPORT = "无法导出日志";
    /// Escalation for failures without a reliable diagnosis.
    private static final String RETRY = "暂时无法确定原因。请重试，若问题持续，请导出日志并联系维护团队。";

    /// Short player-facing text and optional support details.
    @NotNullByDefault
    record Message(String summary, String action, String details) {
        /// Formats the reason and action for a surface that only has one text element.
        String inline() {
            if (action.isEmpty()) return summary;
            return summary + (summary.endsWith("。") ? "" : "。") + action;
        }
    }

    /// No instances.
    private SaoErrorPresentation() {
    }

    /// Translates a failure reported by the launcher state or installer.
    static Message describe(String raw) {
        String headline = raw.strip().startsWith("Link Start") ? "无法启动游戏" : "操作未完成";
        return describe(headline, raw, null);
    }

    /// Translates a backend diagnostic in a known operation.
    static Message describe(String headline, String diagnostic) {
        return describe(headline, diagnostic, null);
    }

    /// Translates a failure reported by an operation with a known user-facing name.
    static Message describe(String headline, Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null)
            cause = cause.getCause();
        return describe(headline, Objects.toString(cause.getMessage(), cause.getClass().getSimpleName()), cause);
    }

    /// The legacy launcher state also publishes this successful import notice through its message property.
    static boolean isNotice(@Nullable String raw) {
        return raw != null && raw.startsWith("已导入本地整合包");
    }

    /// Matches backend diagnostics in priority order so a specific failure keeps its own recovery instructions.
    private static Message describe(String headline, String raw, @Nullable Throwable cause) {
        String details = SaoLauncherService.sanitizeDiagnostic(raw);
        if (details.length() > DETAIL_LIMIT) details = details.substring(0, DETAIL_LIMIT) + "\n\n其余详情见导出的日志。";
        String reason = raw.toLowerCase(Locale.ROOT);
        boolean exportingLogs = headline.equals(LOG_EXPORT);
        boolean timedOut = cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException
                || contains(reason, "timed out", "timeout", "超时");
        var mods = MOD_FAILURES.matcher(raw);
        if (mods.find()) {
            String summary = "整合包安装未完成。%s 个模组文件中有 %s 个未能下载。".formatted(mods.group(2), mods.group(1));
            String action = timedOut ? "部分下载请求超时。"
                    : contains(reason, "checksum", "hash mismatch") ? "部分文件未通过完整性校验。"
                    : contains(reason, "http 404", "status 404", "not found") ? "部分文件在下载源上不可用。"
                    : "下载源未能提供全部文件。";
            return new Message(summary, action + "请再次导入同一个整合包。已下载并通过校验的文件可供重试时复用。", details);
        }

        if (cause instanceof SaoAccountException account) return account(headline, account, details);
        if (contains(reason, "设备时间与服务器相差", "电脑时间不对", "clock skew", "时钟偏差"))
            return new Message("设备时间与服务器时间不一致", "请在系统设置中启用自动设置时间，同步后重试。", details);
        if (contains(reason, "空间不够", "空间不足", "disk full", "no space left", "not enough space")) {
            var amount = SPACE_NEEDED.matcher(raw);
            String space = amount.find() ? "仍需释放 " + amount.group(1) + " GB。" : "";
            return new Message("磁盘可用空间不足", space + (exportingLogs
                    ? "请释放磁盘空间后重试。" : "请释放所需空间，或在设置中更换游戏位置后重试。"), details);
        }
        if (contains(reason, "无法检查后台游戏进程", "cim 退出码", "cim退出码"))
            return new Message("无法确认后台游戏是否已退出", "请关闭游戏窗口，再重新打开启动器。", details);
        if (contains(reason, "游戏进程尚未结束", "游戏又在后台启动", "another sao launcher", "游戏仍在运行", "游戏运行中", "请先退出游戏", "占用它的程序"))
            return new Message("游戏文件仍在使用中", "请关闭游戏及其他启动器窗口，再试一次。", details);
        if (contains(reason, "原游戏位置不可用", "请先连接游戏所在磁盘", "找不到游戏位置", "找不到游戏目录"))
            return new Message("游戏位置不可用", "请重新连接游戏所在磁盘，或在设置中选择已有游戏数据的位置。", details);
        if (cause instanceof AccessDeniedException || contains(reason, "权限", "accessdeniedexception", "access is denied", "permission denied", "只读"))
            return new Message(headline, exportingLogs
                    ? "请确认日志保存位置可写后重试。" : "启动器无法访问所需文件。请检查文件夹的读写权限，或选择其他位置。", details);
        if (contains(reason, "beta 测试更新已关闭"))
            return new Message("此文件属于测试更新", "请使用正式版本。参与测试时，可在设置中开启 Beta 更新。", details);
        if (contains(reason, "不会降级", "版本较新", "refusing to downgrade"))
            return new Message("所选文件的版本低于已安装版本", "请使用当前版本或更新版本的文件。", details);
        if (contains(reason, "版本信息已更新"))
            return new Message("版本信息已更新", "请再次导入文件，启动器将按最新版本信息进行校验。", details);
        if (contains(reason, "签名无效", "签名校验", "校验失败", "校验未通过", "checksum", "hash mismatch", "wrong size",
                "size mismatch", "invalid signature", "损坏", "文件不完整或不是这个版本", "入口不匹配", "启动器版本不匹配"))
            return new Message("文件未通过校验", "请重新下载对应版本的官方文件后再导入。", details);
        if (contains(reason, "最新版启动器", "完整启动器", "启动器版本过低", "启动器过旧", "最低启动器"))
            return new Message("需要更新启动器", "请下载最新版启动器并完成更新后重试。", details);
        if (contains(reason, "本地整合包仅支持离线单人"))
            return new Message("当前整合包仅支持离线单人", "如需进入正式服，请导入官方完整整合包。", details);
        if (contains(reason, "不适合快速更新", "与测试补丁对应的官方整合包"))
            return new Message("当前整合包无法应用此更新", "请下载安装对应版本的官方完整整合包。", details);
        if (contains(reason, "官方完整包", "完整整合包", "完整模组包", "整合包尚未安装", "未安装整合包", "整合包未安装"))
            return new Message("需要安装对应版本的完整整合包", "请下载并导入官方完整整合包。", details);
        if (contains(reason, "无效压缩包", "无效的压缩包", "zip end header", "zipexception", "格式不受支持", "这个文件不能导入", "启动器更新 zip 无效", "启动器 jar 无效", "测试启动器更新包无效"))
            return new Message("无法读取所选文件", "请确认文件为完整的官方发布包，再重新导入。", details);
        if (contains(reason, "暂无有效版本信息", "版本清单", "版本信息不可用"))
            return new Message("暂无法取得版本信息", "请检查网络连接，稍后重试。", details);
        if (contains(reason, "离线启动失败"))
            return new Message("无法离线启动游戏", "请修复整合包并确认 Java 17 已就绪，再重试。", details);
        if (contains(reason, "内存超过", "could not reserve enough space", "outofmemoryerror", "insufficient memory"))
            return new Message("无法分配所需的游戏内存", "请在启动器设置中降低内存分配，再启动游戏。", details);
        if (contains(reason, "兼容的 java 17", "可用的 java 17", "需要 java 17", "requires a compatible java 17", "requires a 64-bit java 17", "下载 java 17", "java 17 下载", "runtime download", "downloaded java runtime")) {
            if (contains(reason, "下载失败", "下载超时", "无法下载", "runtime download"))
                return new Message("无法下载 Java 17", "请检查网络后重试，或在设置中选择已安装的兼容版本。", details);
            return new Message("未找到兼容的 Java 17", "请在设置中安装 Java 17，或选择已安装的兼容版本。", details);
        }
        if (contains(reason, "账号服务暂不支持游戏凭证"))
            return new Message("账号服务暂不支持游戏凭证", "请等待服务更新后重试。", details);
        if (contains(reason, "启动凭证", "进服凭证", "启动票据", "invalidticket"))
            return new Message("启动凭证已失效", "请返回启动器，重新选择「Link Start」。", details);
        if (contains(reason, "登录已失效", "无效会话", "invalid session"))
            return new Message("登录会话已失效", "请返回启动器，重新登录后再启动游戏。", details);
        if (contains(reason, "无法解析 argus", "无法解析argus", "argus 地址无法解析"))
            return new Message("无法解析 ARGUS 账号服务地址", "请检查网络连接，稍后重试。", details);
        if (contains(reason, "argus 账号服务响应超时"))
            return new Message("ARGUS 账号服务响应超时", "请稍后重试。", details);
        if (contains(reason, "无法与 argus 账号服务建立安全连接", "无法与argus 账号服务建立安全连接"))
            return new Message("无法与 ARGUS 账号服务建立安全连接", "请检查系统时间和网络连接后重试。", details);
        if (contains(reason, "连接账号服务器失败", "无法连接到身份验证服务器", "账号服务暂不可用", "无法连接 argus 账号服务"))
            return new Message("暂时无法连接 ARGUS 账号服务", "请检查网络，稍后重试。", details);
        if (cause instanceof UnknownHostException || contains(reason, "unknownhostexception", "unresolvedaddressexception", "域名解析"))
            return new Message(headline, "无法解析服务地址。请检查网络连接，稍后重试。", details);
        if (cause instanceof SSLException || contains(reason, "sslexception", "sslhandshakeexception", "pkix path building failed", "安全连接"))
            return new Message(headline, "无法建立安全连接。请检查设备时间和网络连接后重试。", details);
        if (timedOut) return new Message(headline, "服务响应超时。请稍后重试。", details);
        if (cause instanceof ConnectException || contains(reason, "connectexception", "connection refused", "failed to connect", "连接被拒绝"))
            return new Message(headline, "无法连接服务。请检查网络，稍后重试。", details);
        if (cause instanceof NoSuchFileException || contains(reason, "nosuchfileexception", "找不到指定的文件"))
            return new Message(headline, "所需文件已移动或无法找到。请重新选择文件或游戏位置。", details);
        if (contains(reason, "名字须为", "昵称限"))
            return new Message("角色名称格式无效", "请使用 3 至 16 位英文字母、数字或下划线。", details);
        if (contains(reason, "已取消", "用户取消", "cancellationexception"))
            return new Message("操作已取消", "", details);
        if (headline.equals("操作未完成")) {
            if (contains(reason, "整合包", "模组安装", "pack install")) headline = "整合包操作未完成";
            else if (contains(reason, "下载", "downloadexception")) headline = "下载未完成";
            else if (contains(reason, "卸载")) headline = "卸载未完成";
        }
        return new Message(headline, exportingLogs ? "请重试。" : RETRY, details);
    }

    /// Account errors retain curated validation and server policy messages.
    private static Message account(String headline, SaoAccountException account, String details) {
        int stop = details.indexOf('。');
        if (account.transportReason() != SaoAccountException.TransportReason.NONE && stop > 0
                && stop + 1 < details.length())
            return new Message(details.substring(0, stop), details.substring(stop + 1), "");
        if (details.isBlank()) return new Message(headline, RETRY, "");
        if (details.indexOf('\n') >= 0 || details.length() > 140 || details.contains("[authentication data omitted]"))
            return new Message(headline, RETRY, details);
        return new Message(details, "", "");
    }

    /// Checks a normalized error for any of the provided stable diagnostic fragments.
    private static boolean contains(String text, String... fragments) {
        for (String fragment : fragments) if (text.contains(fragment)) return true;
        return false;
    }
}
