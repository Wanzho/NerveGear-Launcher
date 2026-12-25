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

import com.google.gson.JsonObject;
import org.jackhuang.hmcl.auth.*;
import org.jackhuang.hmcl.auth.authlibinjector.*;
import org.jackhuang.hmcl.auth.yggdrasil.YggdrasilSession;
import org.jackhuang.hmcl.game.Arguments;
import org.jackhuang.hmcl.game.LaunchOptions;
import org.jackhuang.hmcl.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import java.net.URI;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

/// An engine-owned HMCL injector account with no offline fallback, protected-store persistence or password handoff.
@NotNullByDefault
final class SaoOathLaunchAccount extends AuthlibInjectorAccount {
    /// Issues the short-lived instance file only after installation and final authentication are complete.
    @FunctionalInterface
    @NotNullByDefault
    interface TicketIssuer {
        /// Creates one owner-only launch handoff; all ticket bytes remain out of arguments and logs.
        SaoOathLaunchTicket issue(Path instance, String server) throws Exception;
    }

    /// The exact refreshed session whose stable profile was checked by GET /sao/account.
    private final YggdrasilSession session;
    /// The bounded same-origin transport used for the final launch validation.
    private final SaoAccountClient client;
    /// Public metadata prefetched through the checked account transport.
    private final String metadata;
    /// Bundled and SHA-256-verified Java agent.
    private final AuthlibInjectorArtifactInfo artifact;
    /// Optional companion for official game authentication.
    private final @Nullable Path gameDns;
    /// Account API root captured at preparation, preventing later endpoint changes from rebinding the bearer.
    private final String api;
    /// Ensures signout, account switching or uninstall cannot launch a previously prepared token.
    private final BooleanSupplier active;
    /// Clears the controller's ephemeral state after a revoked/expired token.
    private final Runnable invalid;
    /// Bound to this exact prepared session and generation.
    private final TicketIssuer tickets;

    /// Creates an account solely from an already authenticated refreshed session, never from an offline name.
    SaoOathLaunchAccount(AuthlibInjectorServer server, AuthlibInjectorArtifactProvider provider, String name,
                         YggdrasilSession session, SaoAccountClient client, String metadata,
                         AuthlibInjectorArtifactInfo artifact, @Nullable Path gameDns, BooleanSupplier active, Runnable invalid, TicketIssuer tickets) {
        super(AccountID.generate(), server, provider, name, session);
        this.session = session; this.client = client; this.metadata = metadata; this.artifact = artifact; this.gameDns = gameDns;
        this.api = server.getUrl(); this.active = active; this.invalid = invalid; this.tickets = tickets;
    }

    /// The public issuing API namespace for local play-time accounting.
    URI apiRoot() { return URI.create(api); }

    /// Stable ARGUS ID profile key, preserved across nickname changes.
    String profileId() { return session.getSelectedProfile().getId().toString().replace("-", ""); }

    /// Mints a ticket immediately before process construction, refusing stale prepared accounts.
    SaoOathLaunchTicket ticket(Path instance, String server) throws Exception {
        if (!active.getAsBoolean()) throw new SaoAccountException("请重新登录 ARGUS ID", "invalidSession");
        return tickets.issue(instance, server);
    }

    /// Validates the refreshed SAO token immediately before game process construction and attaches the pinned agent.
    /// The game receives only a game-scoped token (join and validate only); the launcher session token stays in this
    /// process. A missing endpoint stops only the launch. Keep the session for a later explicit retry.
    @Override public synchronized AuthInfo logIn() throws AuthenticationException {
        try {
            if (!active.getAsBoolean()) throw new SaoAccountException("请重新登录 ARGUS ID", "invalidSession");
            if (!api.equals(client.root().toString())) throw new SaoAccountException("账号地址已改变，请重新登录", "invalidSession");
            JsonObject validate = new JsonObject(); validate.addProperty("accessToken", session.getAccessToken());
            validate.addProperty("clientToken", session.getClientToken());
            client.json("POST", "authserver/validate", validate, null);
            String gameToken = gameToken();
            if (!active.getAsBoolean()) throw new SaoAccountException("请重新登录 ARGUS ID", "invalidSession");
            AuthInfo full = session.toAuthInfo();
            return new InjectedAuth(new AuthInfo(full.getUsername(), full.getUUID(), gameToken, full.getUserType(), full.getUserProperties()),
                    artifact, api, metadata, gameDns);
        } catch (SaoAccountException failure) {
            // A transport outage or rate limit rejects this attempt, but does not revoke the issuing session.
            if (!SaoOathAccounts.transientFailure(failure) && !"gameTokenUnavailable".equals(failure.code())) invalid.run();
            throw new AuthenticationException(failure.getMessage());
        }
    }

    /// Never substitute the full account session for a missing or invalid game credential.
    private String gameToken() throws SaoAccountException {
        JsonObject reply = client.json("POST", "sao/game-token", new JsonObject(), session.getAccessToken());
        try {
            String token = reply.get("accessToken").getAsString();
            String id = reply.getAsJsonObject("selectedProfile").get("id").getAsString();
            if (!token.matches("[A-Za-z0-9_-]{32,512}") || token.equals(session.getAccessToken()) || !id.equalsIgnoreCase(profileId()))
                throw new SaoAccountException("账号服务响应无效", "invalidResponse");
            Logger.registerAccessToken(token);
            return token;
        } catch (RuntimeException invalid) { throw new SaoAccountException("账号服务响应无效", "invalidResponse"); }
        finally { reply.remove("accessToken"); }
    }

    /// Refuses HMCL's offline fallback so an invalid SAO account can never launch with an offline identity.
    @Override public AuthInfo playOffline() throws AuthenticationException { throw new AuthenticationException("请重新登录 ARGUS ID"); }

    /// Password exchange belongs to the SAO account API; the game launch pipeline cannot initiate another login.
    @Override public AuthInfo logInWithPassword(String password) throws AuthenticationException { throw new AuthenticationException("请在 ARGUS ID 窗口重新登录"); }

    /// Refuses accidental persistence of the memory-only SAO token in HMCL account stores.
    @Override public void writePrivateData(JsonObject output) { throw new IllegalStateException("ARGUS ID 会话不能保存到磁盘"); }

    /// Authentication information whose only extra JVM values are public API metadata and the checked agent path.
    @NotNullByDefault
    private static final class InjectedAuth extends AuthInfo {
        /// Verified agent location.
        private final AuthlibInjectorArtifactInfo artifact;
        /// Captured public API root.
        private final String api;
        /// Base64 public server metadata.
        private final String metadata;
        /// The launcher-owned companion for official game authentication, when applicable.
        private final @Nullable Path gameDns;

        /// Copies the real SAO profile and the game-scoped token into the standard HMCL launch authentication record.
        private InjectedAuth(AuthInfo auth, AuthlibInjectorArtifactInfo artifact, String api, String metadata,
                             @Nullable Path gameDns) {
            super(auth.getUsername(), auth.getUUID(), auth.getAccessToken(), auth.getUserType(), auth.getUserProperties());
            this.artifact = artifact; this.api = api; this.metadata = metadata;
            this.gameDns = gameDns;
        }

        /// Adds the same injector arguments as HMCL, with no password and no legacy stdin account handoff.
        @Override public Arguments getLaunchArguments(@Nullable LaunchOptions options) {
            var arguments = new Arguments();
            if (gameDns != null) arguments = arguments.addJVMArguments("-javaagent:" + gameDns);
            return arguments.addJVMArguments("-javaagent:" + artifact.location() + "=" + api,
                    "-Dauthlibinjector.side=client", "-Dauthlibinjector.yggdrasil.prefetched=" + metadata);
        }
    }
}
