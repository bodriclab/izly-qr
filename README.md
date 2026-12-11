# Izly QR — application Android (non officielle)

Génère en un tap le QR code de paiement Izly, pour un ou plusieurs comptes, et affiche le solde de chaque compte. L'appli utilise le portail web officiel <https://mon-espace.izly.fr>, exactement comme le ferait ton navigateur.

> ⚠️ **Projet non officiel.** Cette application n'est ni développée, ni soutenue, ni approuvée par Izly, S-money, BPCE/Natixis ou les Crous. « Izly » est une marque de ses propriétaires respectifs. Utilisation à tes risques ; le fonctionnement peut casser si le site Izly change.

## Fonctionnalités
- Plusieurs comptes (ex. « Moi », « Léa »), modifiables et supprimables.
- QR de paiement généré en un tap, affiché en plein écran avec la luminosité au maximum ; enregistrement dans la galerie ou partage.
- Solde affiché sur chaque compte : dernière valeur connue immédiatement, puis actualisation à l'ouverture (bouton ⟳ pour forcer).
- Protection anti-blocage : si Izly refuse un code pendant une actualisation, l'appli arrête de réessayer ce compte.
- QR pré-générés en arrière-plan à l'ouverture (au plus une fois toutes les 5 min par compte, jamais pour un compte « code refusé ») : affichage instantané au tap, régénération automatique s'il reste moins d'1 min de validité. Un QR déjà généré est conservé et réaffiché à chaque tap tant qu'il reste valable plus d'une minute (v1.6).
- Historique des dernières opérations par compte (v1.7) : bouton horloge sur la carte ; paiements en rouge, rechargements en vert, solde en haut ; dernier historique affiché tout de suite puis actualisé. Chargé uniquement à l'ouverture de l'écran (jamais en arrière-plan).
- Recharger par carte bancaire (v1.8) : bouton carte sur chaque compte (et dans l'historique). L'appli ouvre la page de rechargement officielle d'Izly dans une fenêtre intégrée, déjà connectée ; tu choisis le montant et paies sur le site d'Izly (y compris la validation 3-D Secure de ta banque). L'appli ne lit, ne remplit et ne conserve aucune donnée bancaire (pas de script injecté, https uniquement). À la fermeture, le solde du compte est actualisé et les cookies de la fenêtre sont effacés. Modifier / Supprimer sont passés dans le menu ⋮ de la carte.
- Mises à jour intégrées (depuis la v1.4), voir plus bas.

⚠️ Les QR du site sont **à usage unique et de courte durée** (quelques minutes). Génère-le juste avant de payer.

## Installation
1. Va dans [Releases](https://github.com/bodriclab/izly-qr/releases/latest) et télécharge **`IzlyQR.apk`** depuis ton téléphone (≈ 4 Mo, téléphones ARM : arm64-v8a / armeabi-v7a).
2. Ouvre le fichier. Android demande d'autoriser **« Installer des applis inconnues »** pour l'appli utilisée (Chrome, Fichiers…) : accepte.
3. Installe. Si Play Protect affiche un avertissement : « Plus de détails » → « Installer quand même ».
4. Nécessite **Android 10 ou plus récent**.

Pour passer d'une ancienne version à une nouvelle, installe simplement **par-dessus** (sans désinstaller) : les comptes enregistrés sont conservés.

## Mises à jour
- Au démarrage (au plus une fois toutes les 6 h), l'appli interroge l'API publique GitHub (`/repos/bodriclab/izly-qr/releases/latest`, sans compte ni jeton).
- Si une version plus récente existe, une fenêtre affiche le changelog avec **Mettre à jour**, **Plus tard** ou **Ignorer cette version**.
- **Mettre à jour** télécharge `IzlyQR.apk` de la release, puis ouvre l'installateur Android. La première fois, Android demande d'autoriser Izly QR à installer des applis ; l'installation reprend au retour.
- En cas de problème, la page de la release s'ouvre dans le navigateur pour un téléchargement manuel.
- Vérification manuelle : menu ⋮ → **Vérifier les mises à jour**.
- Sans réseau, ou s'il n'y a pas encore de release, rien ne s'affiche.

## Sécurité et vie privée
- Identifiants et codes secrets sont stockés **uniquement sur le téléphone**, chiffrés (EncryptedSharedPreferences, clé AES-256 dans l'Android Keystore). La sauvegarde système Android est désactivée.
- Ils ne sont envoyés **qu'à Izly** (mon-espace.izly.fr) pour se connecter. Aucun serveur tiers, aucune statistique, aucune publicité.
- La seule autre connexion est la vérification des mises à jour auprès de GitHub (aucune donnée personnelle envoyée).
- Captures d'écran bloquées dans l'appli (FLAG_SECURE).
- Trop d'essais avec un mauvais code peuvent bloquer ton compte Izly : vérifie bien ton code.

## Compiler soi-même
Prérequis : JDK 17 et le SDK Android (API 34).
```bash
export JAVA_HOME=/chemin/vers/jdk17 ANDROID_HOME=/chemin/vers/android-sdk
./gradlew testDebugUnitTest assembleRelease
```
APK : `app/build/outputs/apk/release/app-release.apk` (minifié avec R8, signé avec la clé debug de ta machine). Un APK signé avec une autre clé que celle des releases ne peut pas s'installer par-dessus : désinstalle d'abord (les comptes seront perdus).

### Publier une release
1. Incrémente `versionCode` et `versionName` (format `vX.Y`) dans `app/build.gradle.kts`.
2. Compile, puis crée une release GitHub dont le tag est **exactement** `versionName` (ex. `v1.5`) et joins l'APK sous le nom **`IzlyQR.apk`**.

## Structure
- `app/src/main/java/fr/izly/qrhelper/IzlyClient.kt` : connexion au portail, génération du QR, lecture du solde (OkHttp).
- `AccountStore.kt` / `BalanceStore.kt` : stockage chiffré des comptes et cache des soldes.
- `Updater.kt` : vérification et installation des mises à jour.
- `capture/network-notes.md` : notes sur les requêtes du portail.

## Licence
[MIT](LICENSE) © bodriclab

## Historique : source des données et fiabilité

Le portail web n'expose pas d'API JSON documentée ; deux clients open source indépendants
([Izliw](https://github.com/ecnivtwelve/Izliw) en TypeScript, `izlyclient` en Dart) lisent des fragments HTML :

- `GET /Home/GetPayments` (requête XHR) : paiements ;
- `GET /Home/GetTopups` : rechargements.

Chaque opération est un `<li class="list-group-item">` avec `.operation-type` (libellé), `.oeration-date`
(faute d'orthographe côté portail, format `dd/MM/yyyy HH:mm`), `.operation-amount` (ex. `-3,30 €`) et un `.badge` (statut, ex. « Succès »).
Le signe vient de la liste (paiement = négatif, rechargement = positif ; un `+` explicite dans la liste des paiements = remboursement).
Aucune pagination connue : on garde les 50 opérations les plus récentes.

**Fiabilité : moyenne.** Les points d'accès et les noms de classes sont confirmés par deux sources, mais n'ont pas été vérifiés
en direct (pas d'identifiants de test). L'analyseur a donc des solutions de repli (autres noms de classes, tableaux HTML, balayage du texte,
JSON) ; si rien n'est lisible, l'écran affiche « Historique indisponible pour le moment » sans toucher aux fonctions QR.

## Recharger : page utilisée et fiabilité

La fenêtre ouvre `https://mon-espace.izly.fr/Home/Recharge` (« Recharger mon compte »), l'adresse lue par le client open source
Dart `izlyclient` (liste des cartes bancaires, puis `Home/RechargeConfirm` / `Home/PaymentCreateRequest`). L'appli vérifie d'abord
que cette page répond ; sinon elle ouvre l'accueil du portail, où le menu « Recharger » reste accessible.

**Fiabilité : moyenne à bonne** pour l'adresse, **non vérifiée en direct** (pas d'identifiants de test), et jamais testée avec un vrai paiement.
Les cookies de session (dont `.ASPXAUTH`) sont ceux de la connexion faite par l'appli (même mécanisme que le QR) ; ils sont copiés dans le
`CookieManager` de la WebView, puis effacés à la fermeture.
