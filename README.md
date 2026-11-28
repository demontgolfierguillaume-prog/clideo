# Clideo

Application Android pour détecter une vidéo pendant la lecture et l’enregistrer sur le téléphone.

## Utilisation

1. Ouvre une page HTTPS dans l’application, puis lance la vidéo.
2. Touche **Vidéos détectées**. Si la liste HLS principale apparaît, choisis **Qualité maximale**.
3. Touche **Télécharger** et garde l’application ouverte pendant le transfert.
4. Retrouve le fichier dans **Téléchargements → Video Android**.

Les sous-titres incrustés restent dans l’image. Les fichiers VTT et SRT détectés peuvent être enregistrés à côté de la vidéo. L’application prend en charge les MP4 et WebM directs ainsi que les flux HLS à la demande contenant des segments MPEG-TS compatibles.

## Compilation

Android 10 ou plus récent est requis pour utiliser l’application. Pour compiler, installe le JDK 17, le SDK Android 35 et les Build Tools 35.0.0. Ouvre le projet dans Android Studio ou exécute `gradlew.bat assembleDebug` sur Windows et `./gradlew assembleDebug` sur macOS ou Linux.

L’APK de compilation se trouve dans `app/build/outputs/apk/debug/`. L’APK testé est disponible dans les releases du dépôt.
