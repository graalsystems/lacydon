// SPDX-License-Identifier: Apache-2.0
/*
 * Interactive documentation of the contract (decision D3 of 2026-10-27), page served by graal-api.
 *
 * Two ways of being opened:
 *  - EMBEDDED by the console (route /$tenant/api-docs, same-origin iframe): the console sends the
 *    user's session by postMessage ({ type: 'graal.api-docs.session', token, tenant, lang }),
 *    and sends it again at each token renewal. The token lives only in this page's memory: no
 *    URL, no storage, no cookie;
 *  - ON ITS OWN (direct link): the document is only read without a token if the operator has published it
 *    (graal.system.api-docs.public); otherwise the page says to go through the console.
 *
 * Swagger UI is configured to load nothing other than this origin: validatorUrl null (otherwise the
 * badge queries validator.swagger.io), queryConfigEnabled false (?url= / ?configUrl= ignored), and the
 * token is NEVER attached to a request to another origin.
 */
(function () {
  'use strict';

  var MESSAGES = {
    fr: {
      waiting: 'Opening the session…',
      loading: 'Loading the contract…',
      signIn: "The documentation of this installation is reserved for signed-in users: open it from the console (user menu, 'API documentation').",
      expired: 'Session expired: reload the page from the console.',
      disabled: "The API documentation is disabled on this installation.",
      failed: "The contract could not be loaded. Try again later."
    },
    en: {
      waiting: 'Opening the session…',
      loading: 'Loading the contract…',
      signIn: 'The documentation of this installation is for signed-in users: open it from the console (user menu, “API documentation”).',
      expired: 'Session expired: reload the page from the console.',
      disabled: 'The API documentation is turned off on this installation.',
      failed: 'The contract could not be loaded. Try again later.'
    }
  };

  var status = document.getElementById('graal-docs-status');
  var embedded = window.parent !== window;
  var lang = /^fr\b/i.test(navigator.language || '') ? 'fr' : 'en';
  var session = null;
  var ui = null;
  var loading = false;

  function say(key) {
    document.documentElement.lang = lang;
    status.textContent = MESSAGES[lang][key];
    status.hidden = false;
  }

  function sameOrigin(url) {
    try {
      return new URL(url, window.location.href).origin === window.location.origin;
    } catch (e) {
      return false;
    }
  }

  function authorize() {
    if (ui && session) {
      ui.preauthorizeApiKey('bearer', session.token);
      ui.preauthorizeApiKey('tenant', session.tenant);
    }
  }

  function render(spec) {
    status.hidden = true;
    ui = window.SwaggerUIBundle({
      spec: spec,
      dom_id: '#graal-docs',
      presets: [window.SwaggerUIBundle.presets.apis],
      layout: 'BaseLayout',
      deepLinking: true,
      docExpansion: 'none',
      defaultModelsExpandDepth: -1,
      displayRequestDuration: true,
      filter: true,
      validatorUrl: null,
      queryConfigEnabled: false,
      persistAuthorization: false,
      requestInterceptor: function (request) {
        if (!sameOrigin(request.url)) {
          delete request.headers.Authorization;
          delete request.headers['X-Tenant'];
        }
        return request;
      },
      onComplete: authorize
    });
  }

  function load() {
    if (loading || ui) return;
    loading = true;
    say('loading');
    var headers = { Accept: 'application/json' };
    if (session) {
      headers.Authorization = 'Bearer ' + session.token;
      headers['X-Tenant'] = session.tenant;
    }
    window
      .fetch('docs/openapi.json', { headers: headers, credentials: 'omit', cache: 'no-cache' })
      .then(function (response) {
        if (response.status === 401) {
          say(embedded ? 'expired' : 'signIn');
          return null;
        }
        if (response.status === 501) {
          say('disabled');
          return null;
        }
        if (!response.ok) {
          say('failed');
          return null;
        }
        return response.json();
      })
      .then(
        function (spec) {
          loading = false;
          if (spec) render(spec);
        },
        function () {
          loading = false;
          say('failed');
        }
      );
  }

  window.addEventListener('message', function (event) {
    if (event.origin !== window.location.origin || event.source !== window.parent) return;
    var data = event.data;
    if (!data || data.type !== 'graal.api-docs.session') return;
    if (typeof data.token !== 'string' || typeof data.tenant !== 'string' || !data.token || !data.tenant) return;
    if (data.lang === 'fr' || data.lang === 'en') lang = data.lang;
    session = { token: data.token, tenant: data.tenant };
    if (ui) authorize();
    else load();
  });

  if (embedded) {
    say('waiting');
    window.parent.postMessage({ type: 'graal.api-docs.ready' }, window.location.origin);
  } else {
    load();
  }
})();
