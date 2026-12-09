# Protocole edge v1 — plateforme ↔ device (MQTT 5)

Contrat partagé par graal-api (`backend/app`, paquet `graal.systems.system.edge`) et l'agent
(`devices/agent/graal_edge_agent`). Décision : [ADR 0085](../docs/adr/0085-edge-evenementiel-mqtt.md).
Toute évolution est **additive** : un champ inconnu est ignoré, un `kind` inconnu est acquitté
`rejected` avec la raison `UNKNOWN_KIND`.

## 1. Transport

- **MQTT 5** sur **WSS 443** (`wss://<hôte de l'API>/mqtt`), TLS vérifié par le magasin de l'hôte (CA
  d'entreprise ajoutable). MQTTS 8883 possible, non requis.
- Broker par défaut : RabbitMQ 4 (plugins `rabbitmq_mqtt`, `rabbitmq_web_mqtt`). Le protocole
  n'utilise **que** du MQTT 5 standard : un broker du client convient. Ni message retenu, ni
  abonnement partagé.
- Client du device : `client_id = graal-<device_id>`, `clean_start = false`, *session expiry
  interval* 604800 s (7 j), QoS 1 partout, *keep alive* 60 s.
- Côté plateforme (broker RabbitMQ) : graal-api parle **AMQP 0.9.1** à l'échange `amq.topic`. Le
  plugin MQTT y traduit les sujets : `/` devient `.` dans la clé de routage
  (`graal/v1/t/d/evt/run` ↔ `graal.v1.t.d.evt.run`). Les événements arrivent dans la file quorum
  `graal.edge.events` (liaison `graal.v1.*.*.evt.#`), consommée par toutes les répliques.

## 2. Sujets

`<t>` = identifiant du locataire, `<d>` = identifiant du device.

| Sujet | Sens | Contenu |
|---|---|---|
| `graal/v1/<t>/<d>/cmd` | plateforme → device | commande signée : `run`, `cancel`, `desired` |
| `graal/v1/<t>/<d>/evt` | device → plateforme | événement signé : `presence`, `run`, `log`, `ack` |

Le device n'a le droit que de **s'abonner** à `…/<t>/<d>/cmd` et de **publier** sur
`…/<t>/<d>/evt` (autorisation par sujet, §5). Un seul sujet par sens : l'ordre des messages d'un
device est conservé.

## 3. Enveloppe signée (les deux sens)

```json
{ "payload": "<base64 des octets JSON du message>", "sig": "<base64 DER ECDSA P-256/SHA-256 sur ces octets>", "kid": "<empreinte de la clé>" }
```

- On signe **les octets** transmis : pas de canonicalisation JSON.
- `kid` = 16 premiers caractères hex du SHA-256 de la clé publique (SubjectPublicKeyInfo DER).
- Commandes : signées par la **clé de la plateforme** (`GRAAL_EDGE_SIGNING_KEY`). Sa clé publique est
  rendue à l'enrôlement (`platform_public_key`) : c'est l'**ancre de confiance** du device. Toute clé
  suivante passe par la liste **endossée** de `GET /api/v1/edge/keys` (§3.1).
- Événements : signés par la **clé du device** (générée sur le boîtier, CSR à l'enrôlement, ADR 0085
  §Sécurité ; la clé publique est en base, comme dans l'ADR 0027).
- Une enveloppe dont la signature, le `kid`, le `tenant` ou le `device` ne correspondent pas est
  **ignorée** côté plateforme (journal WARN, compteur) et acquittée `rejected` côté device.

### 3.1 Clés de la plateforme : ancre, endossement, révocation

Le TLS ne suffit pas à authentifier une clé : un proxy d'entreprise qui le déchiffre (le cas prévu
par `ca_file`), ou qui est compromis, voit HTTPS et WSS. S'il pouvait ajouter sa clé au trousseau du
device, il signerait des `run` exécutés dans `graal-run`. D'où trois règles, appliquées par l'agent :

1. **Ancre (TOFU à l'enrôlement).** La clé reçue dans la réponse de `POST /edge/enroll`
   (`platform_kid`, `platform_public_key`) est la seule acceptée sur la foi du canal, sous la
   protection du code à usage unique. Un nouvel enrôlement repart de sa nouvelle ancre.
2. **Endossement.** `GET /api/v1/edge/keys` rend une **enveloppe §3** dont le message est de
   `kind: "keys"` et contient la liste **complète** des clés. L'agent ne l'applique que si elle est
   signée par une clé **déjà approuvée et encore valide**. Sinon (liste non signée, signature
   invalide, signataire inconnu, `kind` autre que `keys`, une seule entrée fausse, liste vide, aucune
   clé encore valide) : rien n'est ajouté ni retiré, journal WARN, et la commande qui a déclenché la
   relecture est acquittée `rejected` `UNKNOWN_KID`.
3. **La liste fait référence.** Une liste vérifiée **remplace** le trousseau : un `kid` absent est
   retiré, l'ancre comprise (révocation). Une liste dont `at` est plus ancien que la dernière
   appliquée est refusée (rejeu d'une liste authentique mais périmée), sauf si son contenu est le
   même (répliques à l'heure décalée).

Message signé (dans `payload`, octets JSON signés tels quels) :

```json
{
  "v": 1,
  "id": "0b6f4c1e-8a57-4c39-9d0e-2f1a7b3c5d9e",
  "kind": "keys",
  "at": 1800000000000,
  "body": {
    "keys": [
      {"kid": "9f2c1d7a4b8e6f03", "public_key_pem": "-----BEGIN PUBLIC KEY-----\n…\n-----END PUBLIC KEY-----\n"},
      {"kid": "3a7e5b9c1d2f4086", "public_key_pem": "-----BEGIN PUBLIC KEY-----\n…\n-----END PUBLIC KEY-----\n", "not_after": 1800086400}
    ]
  }
}
```

| Champ | Règle |
|---|---|
| `v`, `id`, `kind` | `1`, un UUID, `"keys"` |
| `at` | entier, ms Unix, **heure de signature** ; sert d'anti-rejeu (monotone côté plateforme) |
| `tenant`, `device` | **absents** : la liste vaut pour toute la plateforme (ignorés s'ils sont là) |
| `body.keys` | 1 à 16 entrées `{kid, public_key_pem (PEM SPKI, EC P-256), not_after?}`, `kid` = empreinte de sa clé (§3), sans doublon |
| `not_after` | facultatif, entier, s Unix : au-delà, la clé ne vérifie plus ni commande ni liste. Ne pas le poser sur la clé qui signe la liste |

Enveloppe rendue (le `kid` est celui du **signataire** de la liste, pas forcément le premier listé) :

```json
{"payload": "<base64 du message ci-dessus>", "sig": "<base64 DER ECDSA P-256/SHA-256>", "kid": "3a7e5b9c1d2f4086"}
```

Côté device : relecture au plus toutes les 5 min sur un `kid` inconnu, et **toutes les heures** de
toute façon (c'est elle qui porte la révocation). L'état est rangé dans `platform-keys.json`
(0600, écriture atomique, lié au `device_id` et à l'ancre de l'enrôlement :
`{format: 2, device_id, anchor_kid, at, keys}`). Un fichier aux droits plus larges, d'un autre
enrôlement ou à l'ancien format (liste non endossée) est ignoré : retour à l'ancre, journal WARN.

**Rotation** (clé A → clé B) :

1. graal-api signe les commandes avec B et publie `{B, A}` **signée par A** (A reste listée tant
   qu'elle signe des commandes non échues, 24 h). Un device qui ne connaît que A apprend B.
2. Retrait de A : graal-api publie `{B}`. Signée par A, elle est apprise même par un device qui a
   manqué l'étape 1 ; signée par B, seulement par ceux qui ont vu l'étape 1. Garder la clé privée
   A pour signer la liste au moins le temps d'absence maximal d'un device (7 j de session + 1 h).
3. **Fuite de A** : publier tout de suite `{B}` signée par A. Un device bascule à sa relecture
   suivante (≤ 1 h). Limite : celui qui détient A peut aussi signer une liste ; tant que le device
   n'a pas appliqué `{B}`, l'intrus qui est sur le chemin peut faire la course. Un device dont
   l'ancre est perdue ou compromise se **ré-enrôle** (nouveau code).

## 4. Messages

Champs communs du message (dans `payload`) :

| Champ | Type | Règle |
|---|---|---|
| `v` | entier | `1` |
| `id` | UUID | unique ; clé d'idempotence (le receveur ignore un `id` déjà vu) |
| `kind` | chaîne | voir ci-dessous |
| `tenant`, `device` | chaînes | doivent être ceux du sujet |
| `at` | entier, ms Unix | horodatage de l'émetteur |
| `body` | objet | propre au `kind` |

### 4.1 Commandes (plateforme → device)

| `kind` | Champs propres | Règle |
|---|---|---|
| `run` | `not_after` (s Unix), `body = {run_id, job_id, project_id, spec: EdgeRunSpec}` | Passé `not_after`, le device ne lance pas : `ack` `expired`. Côté broker, la plateforme pose aussi `expiration` (AMQP) : une commande échue n'est jamais livrée. Le device ne voit **pas** de *message expiry interval* (RabbitMQ 4.3.6, banc E0) : seul `not_after` signé fait foi pour lui. Un `run_id` déjà connu → `ack` `duplicate`, sans relance |
| `cancel` | `body = {run_id}` | Arrête le Job ou le Deployment du run ; événement `run` `killed` |
| `desired` | `generation` (entier croissant), `body = {services: [EdgeRunSpec + run_id]}` | État **complet** des services continus voulus. Le device converge (crée, met à jour, supprime) et ignore une `generation` ≤ celle déjà appliquée. Envoyé par la plateforme à chaque changement **et** en réponse à une `presence` dont `generation_applied` est en retard |

`EdgeRunSpec` (v1) :

```json
{
  "type": "python | docker | bash | notebook",
  "mode": "batch | service",
  "image": "harbor.example/graal/runtime-python@sha256:…",
  "command": ["/bin/sh", "/graal/run.sh"],
  "env": {"CLE": "valeur"},
  "files": [{"path": "run.sh", "mode": "0755", "content_b64": "…"}],
  "resources": {"cpu": "500m", "memory": "512Mi"},
  "ports": [{"name": "http", "port": 8080}],
  "timeout_s": 3600
}
```

`files` est monté en lecture seule dans `/graal`. Pas de Secret : en v1, aucune identité ne part vers
un device (ADR 0085). L'agent pose lui-même le gabarit PSA `restricted` (non-root, drop ALL, seccomp
`RuntimeDefault`, racine en lecture seule, `/tmp` en `emptyDir`), un ServiceAccount sans jeton et une
NetworkPolicy qui refuse l'entrée. Il **refuse** (`ack` `rejected`) une spec qui sort de sa politique
locale (`/etc/graal/policy.yaml` : registres autorisés, plafonds CPU/mémoire, types autorisés).

### 4.2 Événements (device → plateforme)

| `kind` | `body` | Effet côté plateforme |
|---|---|---|
| `presence` | `{online, agent_version, k3s_version, capacity: {cpu, memory}, generation_applied}` | `Device.online`, `last_seen`, `agent_version` ; renvoie `desired` si `generation_applied` est en retard. Le **Will** MQTT est une `presence` `online:false` signée à la connexion |
| `ack` | `{message_id, outcome: accepted \| rejected \| duplicate \| expired, reason?}` | État de livraison de la commande (`device_message.state`) ; `rejected` ou `expired` sur un `run` → run `failed` avec la raison (`RUN_REJECTED`, `RUN_EXPIRED`) |
| `run` | `{run_id, status: running \| complete \| failed \| killed, reason?, exit_code?, results?}` | Statut du run, avec les mêmes effets que `RunEventWatcher` (résultats `GRAAL_RUN_RESULTS`, artefacts, notifications, déclencheurs). **Un statut terminal ne se réécrit pas** |
| `log` | `{run_id, seq, lines: [{t, s, l}]}` ou `{run_id, seq, enc: "gzip+base64", data}` | Ajouté à `s_system.device_run_log`, plafonné par run ; relu par `GET /jobs/{id}/runs/{id}/logs`. `seq` croissant par run, doublons ignorés |

Les statuts sont ceux de graal (`RunEventWatcher`, `JobManager.TERMINAL`) : la console n'a rien à
apprendre.

## 5. Authentification et autorisation au broker

- Nom d'utilisateur MQTT : `<d>`. Mot de passe : jeton court signé par la clé du device :
  `GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<base64url(sig)>`, avec `sig` = ECDSA P-256/SHA-256 de
  `GRAAL-EDGE-MQTT-V1\n<t>\n<d>\n<exp>\n<nonce>`. `exp` ≤ maintenant + 300 s ; nonce de 16 à 64
  `[A-Za-z0-9_-]`.
- Le broker délègue à graal-api (`rabbitmq_auth_backend_http`, derrière `cache`) sur une route
  **interne**, refusée par l'Ingress : `/internal/edge/broker/{user,vhost,resource,topic}`. graal-api
  vérifie le jeton contre la clé publique du device. Il n'accorde que `read` sur la clé
  `graal.v1.<t>.<d>.cmd` et `write` sur `graal.v1.<t>.<d>.evt`. Tout le reste est refusé : autre
  device, autre locataire, `#`, échange autre que `amq.topic`.
- Le broker demande aussi (mesuré au banc E0) : `resource exchange amq.topic read|write` et
  `resource queue mqtt-subscription-graal-<d>qos1 configure|read|write` (et la file de Will
  `mqtt-will-graal-<d>`). `client_id` arrive sur `user`, `vhost`, `resource` et en
  `variable_map.client_id` sur `topic` : il **doit** valoir `graal-<d>` partout, sinon un device
  reprend la session d'un autre. Un refus d'ACL coupe la connexion (DISCONNECT 0x80) — pour un sujet
  que la connexion n'a pas encore utilisé (voir Révocation).
- Durée du jeton : 300 s au plus (revue sécurité). Il n'est vérifié qu'au CONNECT.
- **Révocation** (dette 61, 2026-10-23). Le plugin MQTT de RabbitMQ ne redemande pas au hook un droit
  de sujet déjà accordé sur la connexion : un device supprimé gardait la sienne et publiait encore
  sa présence (mesuré sur dev : 186 s sans coupure, aucun appel au hook). Quand un device est
  supprimé, graal-api :
  1. retire ses commandes en attente (`withdrawn`, `DEVICE_REVOKED`) et vide son état désiré ;
  2. fait échouer ses runs ouverts (`failed`, raison `DEVICE_REVOKED`) ;
  3. **coupe sa connexion** en supprimant ses files de session MQTT (`mqtt-subscription-graal-<d>qos1`,
     `qos0`, `mqtt-will-graal-<d>`) par son propre compte AMQP, sans tag : `configure` sur ces seuls
     noms (mesuré sur 4.3.6 : connexion Web MQTT coupée en 0,01 s ; un autre nom reste refusé). Les
     commandes en attente dans la session partent avec elle. La coupure est rejouée après le cache
     d'authentification du broker (15 s) + 2 s : une reconnexion dans cette fenêtre retrouverait une
     décision `allow` en cache ; ensuite, le hook refuse (device inconnu).
  Un broker du client doit accorder le même `configure` au compte de la plateforme ; sinon, la
  connexion ouverte d'un device révoqué tient jusqu'à la suivante.
- Le compte AMQP de graal-api est un utilisateur interne au broker (identifiants dans Infisical),
  jamais délégué.

## 6. Hors ligne

- Commandes : gardées par la session persistante du broker (7 j). Au-delà, ou après `not_after`,
  elles ne s'exécutent pas. L'état désiré se reconstruit à la reconnexion (`presence` →
  `desired`).
- Événements : l'agent les range dans une file locale (SQLite sur PVC) et les rejoue dans l'ordre.
  La plateforme est idempotente par `id`. Priorité d'envoi : `ack` et `run`, puis `presence`, puis
  `log`. Les logs sont plafonnés (par défaut 10 000 lignes par run côté device).

## 7. Enrôlement et routes HTTP (additions au contrat `merged.yaml`)

| Route | Accès | Corps → réponse |
|---|---|---|
| `POST /api/v1/enrollments` (existante) | `/tenant/admin` | réponse **augmentée** de `code` (`XXXX-XXXX`, 8 caractères `[A-Z2-9]` sans ambiguïté, usage unique, 24 h, stocké en empreinte) et `install_command`. Le PKCS#12 de l'ADR 0027 reste rendu (mode `kubeconfig`) |
| `POST /api/v1/edge/enroll` | **publique**, même borne de corps et de débit que `POST /devices` | `{code, csr (PEM PKCS#10, clé EC P-256), name?, agent_version}` → 201 `{device_id, tenant, platform_kid, platform_public_key (PEM), mqtt: {url, topic_cmd, topic_evt, username}}`. Le code est consommé **avant** la création (comme l'enrôlement de 0027). Refus nommés en 400 : `ENROLLMENT_REFUSED` (code inconnu, expiré, déjà utilisé, CSR illisible ou pas en P-256) |
| `GET /api/v1/edge/keys` | publique | 200 : une **enveloppe signée §3** `{payload, sig, kid}` dont le message est de `kind: "keys"` et porte la liste complète `{kid, public_key_pem, not_after?}` (§3.1). Signée par une clé que les devices approuvent déjà (pendant une rotation : l'ancienne). L'agent ne lit que `payload`, `sig` et `kid` : un champ `keys` en clair peut rester au premier niveau (contrat additif), il est ignoré |
| `GET /api/v1/edge/install.sh` | publique, sans secret | le script d'installation, paramétré par l'URL de l'API |
| `/internal/edge/broker/{user,vhost,resource,topic}` | **interne** (refusée par l'Ingress, joignable par le broker seul) | contrat de `rabbitmq_auth_backend_http` (POST formulaire → `allow` / `deny`) |

Le device créé par `edge/enroll` a `target.mode = "agent"`. La signature de son CSR est vérifiée
(preuve de possession), puis sa clé publique est rangée comme celle de l'ADR 0027.
