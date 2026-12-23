/*
 * The contents of this file are subject to the terms of the Common Development and
 * Distribution License (the License). You may not use this file except in compliance with the
 * License.
 *
 * You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
 * specific language governing permission and limitations under the License.
 *
 * When distributing Covered Software, include this CDDL Header Notice in each file and include
 * the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
 * Header, with the fields enclosed by brackets [] replaced by your own identifying
 * information: "Portions Copyright [year] [name of copyright owner]".
 *
 * Copyright 2016 ForgeRock AS.
 * Portions Copyright 2026 3A Systems, LLC.
 */
package org.opends.server.protocols.http.authz;

import static org.forgerock.http.filter.Filters.chainOf;
import static org.forgerock.http.handler.HttpClientHandler.OPTION_KEY_MANAGERS;
import static org.forgerock.http.handler.HttpClientHandler.OPTION_SSL_CIPHER_SUITES;
import static org.forgerock.http.handler.HttpClientHandler.OPTION_SSL_ENABLED_PROTOCOLS;
import static org.forgerock.http.handler.HttpClientHandler.OPTION_TRUST_MANAGERS;
import static org.forgerock.opendj.rest2ldap.authz.Authorization.newConditionalOAuth2ResourceServerFilter;
import static org.forgerock.opendj.rest2ldap.authz.ConditionalFilters.newConditionalFilter;
import static org.forgerock.util.Utils.closeSilently;
import static org.opends.messages.ConfigMessages.ERR_CONFIG_OAUTH2_CONFIG_ERROR;
import static org.opends.messages.ConfigMessages.ERR_CONFIG_OAUTH2_INVALID_JSON_POINTER;
import static org.opends.server.core.DirectoryServer.getIdentityMapper;
import static org.opends.server.core.DirectoryServer.getKeyManagerProvider;
import static org.opends.server.core.DirectoryServer.getTrustManagerProvider;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.forgerock.http.Filter;
import org.forgerock.http.HttpApplicationException;
import org.forgerock.http.handler.HttpClientHandler;
import org.forgerock.http.oauth2.AccessTokenException;
import org.forgerock.http.oauth2.AccessTokenInfo;
import org.forgerock.http.oauth2.AccessTokenResolver;
import org.forgerock.http.oauth2.resolver.CachingAccessTokenResolver;
import org.forgerock.http.protocol.Response;
import org.forgerock.http.protocol.Status;
import org.forgerock.json.JsonException;
import org.forgerock.json.JsonPointer;
import org.forgerock.opendj.config.server.ConfigException;
import org.forgerock.opendj.ldap.DN;
import org.forgerock.opendj.rest2ldap.authz.ConditionalFilters.ConditionalFilter;
import org.forgerock.opendj.server.config.server.HTTPOauth2AuthorizationMechanismCfg;
import org.forgerock.util.Options;
import org.forgerock.util.PerItemEvictionStrategyCache;
import org.forgerock.util.promise.Promise;
import org.forgerock.util.time.Duration;
import org.forgerock.util.time.TimeService;
import org.opends.server.core.DirectoryServer;
import org.opends.server.core.ServerContext;
import org.opends.server.types.CryptoManager;
import org.opends.server.types.DirectoryException;

/**
 * Abstract Authorization Mechanism injecting an {@link AuthenticatedConnectionContext} from an OAuth2 access token
 * resolved with an {@link AccessTokenResolver}.
 *
 * @param <T>
 *          Type of the configuration required by the OAuth2 authorization mechanism.
 */
abstract class HttpOAuth2AuthorizationMechanism<T extends HTTPOauth2AuthorizationMechanismCfg> extends
    HttpAuthorizationMechanism<T>
{
  private static final int HTTP_OAUTH2_PRIORITY = 100;
  private static final ScheduledExecutorService CACHE_EVICTOR = Executors.newSingleThreadScheduledExecutor();

  protected final T config;
  protected final ServerContext serverContext;
  private final ConditionalFilter delegate;
  // Guarded by this. Retirement detaches the client and gives the last lookup responsibility for closing it.
  private HttpClientHandler httpClient;
  private int pendingLookups;

  HttpOAuth2AuthorizationMechanism(T config, ServerContext serverContext) throws ConfigException
  {
    super(config.dn(), HTTP_OAUTH2_PRIORITY);
    this.config = config;
    this.serverContext = serverContext;

    try
    {
      new JsonPointer(config.getAuthzidJsonPointer());
    }
    catch (JsonException e)
    {
      throw new ConfigException(ERR_CONFIG_OAUTH2_INVALID_JSON_POINTER.get(
          config.dn(), config.getAuthzidJsonPointer(), e.getMessage()), e);
    }

    try
    {
      delegate = newDelegate();
    }
    catch (ConfigException | RuntimeException | Error e)
    {
      close();
      throw e;
    }
  }

  private ConditionalFilter newDelegate() throws ConfigException
  {
    AccessTokenResolver resolver = newAccessTokenResolver();
    if (config.isAccessTokenCacheEnabled())
    {
      final Duration expiration = Duration.duration(config.getAccessTokenCacheExpiration(), TimeUnit.SECONDS);
      final PerItemEvictionStrategyCache<String, Promise<AccessTokenInfo, AccessTokenException>> cache =
          new PerItemEvictionStrategyCache<String, Promise<AccessTokenInfo, AccessTokenException>>(CACHE_EVICTOR,
              expiration);
      cache.setMaxTimeout(expiration);
      resolver = new CachingAccessTokenResolver(TimeService.SYSTEM, resolver, cache);
    }

    final ConditionalFilter oauth2Filter = newConditionalOAuth2ResourceServerFilter(
        "no_realm", config.getRequiredScope(), resolver, "u:{" + config.getAuthzidJsonPointer()+"}");
    Filter lookup = oauth2Filter.getFilter();
    if (httpClient != null)
    {
      lookup = trackLookups(lookup);
    }
    return newConditionalFilter(chainOf(lookup, new InternalProxyAuthzFilter(
        getIdentityMapper(config.getIdentityMapperDN()), serverContext.getSchema())), oauth2Filter.getCondition());
  }

  abstract AccessTokenResolver newAccessTokenResolver() throws ConfigException;

  @Override
  final ConditionalFilter getDelegate()
  {
    return delegate;
  }

  final HttpClientHandler newHttpClient(DN trustManagerDN, DN keyManagerDN) throws ConfigException
  {
    try
    {
      httpClient = new HttpClientHandler(toHttpOptions(trustManagerDN, keyManagerDN));
      return httpClient;
    }
    catch (HttpApplicationException e)
    {
      throw new ConfigException(ERR_CONFIG_OAUTH2_CONFIG_ERROR.get(config.dn(), e.getMessage()), e);
    }
  }

  private Filter trackLookups(Filter filter)
  {
    return (context, request, next) -> {
      final HttpClientHandler client;
      synchronized (this)
      {
        client = httpClient;
        if (client == null)
        {
          // A request may have selected the old route just before it was rebound.
          return Response.newResponsePromise(new Response(Status.SERVICE_UNAVAILABLE));
        }
        pendingLookups++;
      }

      // A successful handoff also completes the outer promise, so release only once.
      AtomicBoolean finished = new AtomicBoolean();
      Runnable release = () -> {
        if (finished.compareAndSet(false, true))
        {
          lookupFinished(client);
        }
      };
      try
      {
        return filter.filter(context, request, (ctx, req) -> {
          // The handler can retire this client synchronously on its own I/O thread.
          // Keep the lookup counted until the handler returns its promise.
          try
          {
            return next.handle(ctx, req);
          }
          finally
          {
            release.run();
          }
        }).thenFinally(release);
      }
      catch (RuntimeException | Error e)
      {
        release.run();
        throw e;
      }
    };
  }

  private synchronized void lookupFinished(HttpClientHandler client)
  {
    if (--pendingLookups == 0 && httpClient == null)
    {
      // Apache close() joins the reactor thread. Never do that from its own I/O callback.
      CompletableFuture.runAsync(() -> closeSilently(client));
    }
  }

  @Override
  public final void close()
  {
    final HttpClientHandler client;
    synchronized (this)
    {
      client = httpClient;
      httpClient = null;
      if (pendingLookups != 0)
      {
        return;
      }
    }
    closeSilently(client);
  }

  private static Options toHttpOptions(DN trustManagerDN, DN keyManagerDN) throws ConfigException
  {
    try
    {
      final Options options = Options.defaultOptions();
      options.set(OPTION_TRUST_MANAGERS, trustManagerDN != null
          ? getTrustManagerProvider(trustManagerDN).getTrustManagers() : null);
      options.set(OPTION_KEY_MANAGERS, keyManagerDN != null
          ? getKeyManagerProvider(keyManagerDN).getKeyManagers() : null);
      CryptoManager cryptoManager = DirectoryServer.getInstance().getServerContext().getCryptoManager();
      options.set(OPTION_SSL_CIPHER_SUITES, new ArrayList<>(cryptoManager.getSslCipherSuites()));
      options.set(OPTION_SSL_ENABLED_PROTOCOLS, new ArrayList<>(cryptoManager.getSslProtocols()));
      return options;
    }
    catch (DirectoryException e)
    {
      throw new ConfigException(e.getMessageObject(), e);
    }
  }
}
