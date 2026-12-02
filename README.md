# SyncDoc pour Android

Client Android pour [sync-doc-server](../sync-doc-server). L'**APK fait environ 85 Ko** : application en Kotlin avec les vues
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
- L'écran principal est un explorateur du dossier synchronisé :
  - **appui** : ouvrir un dossier, ou ouvrir un fichier avec l'application adaptée ;
  - **appui long** : partager, copier un **lien public**, renommer, supprimer.
- Menu **Importer** : choisir des fichiers dans n'importe quelle source (Téléchargements, Drive…) et les copier dans le dossier courant.
- Dans le menu **Partager** de toutes les applications, l'entrée **« Ajouter à SyncDoc »** dépose les fichiers dans SyncDoc.
- Une notification signale chaque conflit (votre version est gardée sous `nom (conflit Pixel 8 2026-11-29 14h35).ext`).
- Si un administrateur attribue un autre dossier serveur au compte, l'appli le détecte, le signale par une notification
  et resynchronise entièrement : les fichiers du téléphone sont fusionnés dans le nouveau dossier, sans suppression.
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
| Notifications | signaler les conflits et les changements de dossier serveur |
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

Le moteur de synchronisation tourne sur la JVM. Son test d'intégration fait travailler deux clients contre un vrai
serveur : création, modification, conflit, déplacement, suppression et garde-fou anti-suppression massive.

```sh
docker run -d --name sdtest -p 18080:8080 -e SYNCDOC_ADMIN_USER=admin -e SYNCDOC_ADMIN_PASSWORD=password123 syncdoc-server
SYNCDOC_TEST_URL=http://<ip>:18080 SYNCDOC_TEST_USER=admin SYNCDOC_TEST_PASSWORD=password123 ./gradlew testReleaseUnitTest
```

## Structure

```
app/src/main/java/app/syncdoc/android/
  Api.kt            client REST (HttpURLConnection + org.json)
  SyncEngine.kt     synchronisation bidirectionnelle + état persistant
  SyncJob.kt        planification JobScheduler, notifications
  MainActivity.kt   explorateur, actions, menu
  LoginActivity.kt  connexion
  ShareActivity.kt  cible « Partager vers SyncDoc »
  Prefs.kt          réglages et statut (l'UI écoute les changements)
```
