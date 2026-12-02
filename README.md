# SyncDoc pour Android

Client Android pour [sync-doc-server](../sync-doc-server). L'**APK fait environ 100 Ko** : application en Kotlin avec les vues
natives d'Android, sans AppCompat, Material, WorkManager ni bibliothèque réseau. Seul `androidx.core`
est utilisé, pour `FileProvider`. Android 8.0 (API 26) minimum.

## Ce que fait l'application

- Elle synchronise dans les deux sens le dossier **`/Stockage interne/SyncDoc`**. C'est un dossier normal : la galerie,
  les suites bureautiques et le gestionnaire de fichiers y ont accès directement. Les photos et vidéos reçues
  sont signalées au scanner de médias.
- La synchronisation se fait :
  - à l'ouverture de l'application ;
  - avec le bouton **Synchroniser** ;
  - automatiquement toutes les 15 min via `JobScheduler`, en **Wi-Fi seulement** par défaut (option du menu).
    Les tâches survivent au redémarrage.
- L'écran principal est un explorateur du dossier synchronisé, avec des miniatures pour les photos et vidéos :
  - **appui** : ouvrir un dossier, une photo ou une vidéo dans la visionneuse intégrée, ou un autre fichier avec
    l'application adaptée ;
  - **appui long** : partager, copier un **lien public**, renommer, supprimer (selon vos droits, 🔒 = lecture seule).
- **Visionneuse photo et vidéo** : elle fonctionne hors ligne, puisque les fichiers sont locaux.
  - Glisser à gauche ou à droite pour passer d'un média du dossier à l'autre ; glisser vers le bas pour fermer.
  - Pincer ou toucher deux fois pour zoomer.
  - Les GIF et WebP animés sont lus.
  - Les vidéos se lisent avec les contrôles de lecture.
  - Les boutons ⤴ Partager et ⋮ Ouvrir avec… sont disponibles.
- Menu **Importer** : choisir des fichiers dans n'importe quelle source (Téléchargements, Drive…) et les copier dans
  le dossier courant. À la racine, sans droit d'écriture, ils vont dans votre dossier personnel.
- Dans le menu **Partager** de toutes les applications, l'entrée **« Ajouter à SyncDoc »** dépose les fichiers dans
  SyncDoc : à la racine pour un administrateur, sinon dans votre dossier personnel.
- **Dossiers en lecture seule** (droits donnés sur le serveur) : ils sont synchronisés normalement, mais rien n'y est envoyé.
  - Une modification locale est gardée sous forme de copie `(conflit …)`, puis l'original est restauré.
  - Une suppression locale est annulée.
  - Un nouveau fichier reste uniquement local.

  L'état l'indique : « À jour · N modification(s) non envoyée(s) : dossier en lecture seule ». Si un accès est
  retiré, les fichiers concernés disparaissent de l'appareil, sauf ceux modifiés localement.

- Une notification signale chaque conflit (votre version est gardée sous `nom (conflit Pixel 8 2026-11-29 14h35).ext`).
- Thème clair et sombre automatique.

## Algorithme

L'algorithme est le même que celui du client Windows (voir [sync-doc-windows](../sync-doc-windows)) :
1. Récupérer le flux de changements du serveur.
2. Appliquer ces changements, avec copie en cas de conflit.
3. Scanner le dossier local et envoyer les modifications, avec contrôle de version (`base=<hash>`).

Il conserve les mêmes garde-fous : téléchargements atomiques, fichiers en cours d'écriture reportés, fichiers temporaires
ignorés, et refus de vider le serveur si le dossier local est vide. L'état (`state.json`) est enregistré au fur
et à mesure. Si Android interrompt la tâche, elle reprend là où elle s'était arrêtée.

## Permissions

| Permission | Pourquoi |
|---|---|
| Accès à tous les fichiers (`MANAGE_EXTERNAL_STORAGE`) | lire et écrire le dossier SyncDoc partagé avec les autres apps (demandée au premier lancement) |
| Internet / état du réseau | parler au serveur, respecter l'option Wi-Fi seulement |
| Notifications | signaler les conflits |
| Démarrage | reprogrammer la synchronisation après un redémarrage |

> Google Play limite `MANAGE_EXTERNAL_STORAGE`. Pour un usage auto-hébergé (APK installé directement ou F-Droid),
> cela ne pose pas de problème. Pour une publication sur le Play Store, il faudrait passer par le Storage Access Framework.

## Compilation

Aucun Android Studio n'est nécessaire, Docker suffit :

```sh
./build.sh       # → app/build/outputs/apk/release/app-release.apk
```

L'image `docker/Dockerfile` contient le JDK 17, le SDK Android 35 et Gradle. Avec Android Studio ou un SDK local,
`./gradlew assembleRelease` fonctionne aussi.

L'APK release est signé avec la clé de debug pour pouvoir être installé tout de suite. Configurez votre propre
`signingConfig` dans `app/build.gradle.kts` avant toute distribution.

Installation : `adb install app/build/outputs/apk/release/app-release.apk`, ou copiez l'APK sur le téléphone.

## Tests

Le moteur de synchronisation tourne sur la JVM. Ses tests d'intégration tournent contre un vrai serveur, avec un
compte administrateur :

- deux clients : création, modification, conflit, déplacement, suppression et garde-fou anti-suppression massive ;
- un dossier partagé en lecture seule, puis en écriture, puis retiré.

```sh
docker run -d --name sdtest -p 18080:8080 -e SYNCDOC_ADMIN_USER=admin -e SYNCDOC_ADMIN_PASSWORD=password123 syncdoc-server
SYNCDOC_TEST_URL=http://<ip>:18080 SYNCDOC_TEST_USER=admin SYNCDOC_TEST_PASSWORD=password123 ./gradlew testReleaseUnitTest
```

## Structure

```
app/src/main/java/app/syncdoc/android/
  Api.kt            client REST (HttpURLConnection + org.json)
  SyncEngine.kt     synchronisation bidirectionnelle + état persistant
  Perms.kt          droits de l'utilisateur (lecture seule / écriture par dossier)
  MediaViewerActivity.kt, ZoomImageView.kt, Media.kt   visionneuse photo/vidéo, miniatures
  SyncJob.kt        planification JobScheduler, notifications
  MainActivity.kt   explorateur, actions, menu
  LoginActivity.kt  connexion
  ShareActivity.kt  cible « Partager vers SyncDoc »
  Prefs.kt          réglages et statut (l'UI écoute les changements)
```
