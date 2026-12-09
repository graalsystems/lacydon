// SPDX-License-Identifier: Apache-2.0
/*
 * Documentation interactive du contrat (décision D3 du 2026-10-27), page servie par graal-api.
 *
 * Deux façons d'être ouverte :
 *  - EMBARQUÉE par la console (route /$tenant/api-docs, iframe de même origine) : la console envoie la
 *    session de l'utilisateur par postMessage ({ type: 'graal.api-docs.session', token, tenant, lang }),
 *    et la renvoie à chaque renouvellement du jeton. Le jeton ne vit qu'en mémoire de cette page : ni
 *    URL, ni stockage, ni cookie ;
 *  - SEULE (lien direct) : le document n'est lu sans jeton que si l'exploitant l'a publié
 *    (graal.system.api-docs.public) ; sinon la page dit de passer par la console.
 *
 * Swagger UI est configuré pour ne rien charger d'autre que cette origine : validatorUrl null (sinon le
 * badge interroge validator.swagger.io), queryConfigEnabled false (?url= / ?configUrl= ignorés), et le
 * jeton n'est JAMAIS joint à une requête vers une autre origine.
 */
(function () {
  'use strict';

  var MESSAGES = {
    fr: {
      waiting: 'Ouverture de la session…',
      loading: 'Chargement du contrat…',
      signIn: "La documentation de cette installation est réservée aux utilisateurs connectés : ouvrez-la depuis la console (menu de l'utilisateur, « Documentation de l'API »).",
      expired: 'Session expirée : rechargez la page depuis la console.',
      disabled: "La documentation de l'API est désactivée sur cette installation.",
      failed: "Le contrat n'a pas pu être chargé. Réessayez plus tard."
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
  var lang = /^en\b/i.test(navigator.language || '') ? 'en' : 'fr';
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
