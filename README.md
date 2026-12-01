# Clideo

Application Android pour détecter une vidéo pendant la lecture et l’enregistrer sur le téléphone.

## Utilisation

1. Dans **Naviguer**, tape le nom d’un site, des mots-clés ou une adresse. Les mots-clés ouvrent une recherche Google dans Clideo. Ouvre le résultat de ton choix puis lance la vidéo.
2. Touche **Télécharger la vidéo**. Choisis la résolution parmi celles que le lecteur expose. Certains lecteurs ne proposent qu’une seule qualité ou une résolution inconnue.
3. Touche **Télécharger**. Deux vidéos peuvent être téléchargées en parallèle, même si tu passes à une autre appli. Les suivantes attendent leur tour. Chaque flux HLS récupère jusqu’à cinq segments en parallèle.
4. Dans l’onglet **Téléchargements**, touche la vidéo pour la lire hors ligne dans Clideo. Les fichiers restent aussi accessibles dans **Mes fichiers → Téléchargements → Video Android**.

Sur une page de saison Anime-Sama, **Télécharger des épisodes** permet de sélectionner plusieurs épisodes à la fois et de fixer une résolution maximale pour le lot. Tu peux changer d’onglet pendant la détection. Si tu quittes l’application, elle reprend quand tu reviens et les transferts déjà lancés continuent en arrière-plan.

Glisse vers la gauche ou la droite pour parcourir les onglets. Dans **Téléchargements**, touche **Sélectionner** ou fais un appui long sur une vidéo pour en déplacer ou en supprimer plusieurs à la fois.

La barre verte dans **Téléchargements** indique la progression de lecture. Touche une vidéo pour la reprendre à la dernière position enregistrée. Les vidéos terminées portent la mention **Vu**. Leur menu **⋮** permet aussi de les marquer comme vues ou de réinitialiser leur progression.

Dans **Transferts**, suis la progression et mets chaque téléchargement en pause, reprends-le ou annule-le. Dans la bibliothèque, le menu **⋮** permet aussi de supprimer une vidéo et ses sous-titres associés après confirmation.

Dans le lecteur, touche **Plein écran** pour passer en paysage. Tape deux fois à gauche ou à droite pour reculer ou avancer de cinq secondes. Touche l’image pour afficher les commandes et régler la vitesse.

Dans **Téléchargements**, touche **+ Dossier** pour créer un dossier, puis utilise le menu **⋮** d’une vidéo pour la déplacer. Les dossiers servent à ranger les vidéos dans Clideo.

Les sous-titres incrustés restent dans l’image. Les fichiers VTT et SRT détectés peuvent être enregistrés à côté de la vidéo. Sur différents sites, Clideo peut détecter les MP4 et WebM directs ainsi que les flux HLS à la demande en MPEG-TS ou MP4 fragmenté avec une initialisation unique. La vidéo doit être accessible en HTTPS. Les flux protégés, DASH, le direct et le HLS à pistes séparées ne sont pas pris en charge.

Sur une page vidéo YouTube, lance la lecture, attends la fin de la publicité si nécessaire, puis touche **Télécharger la vidéo**. L’intégration est expérimentale : elle utilise les pistes complètes non protégées déjà exposées par le lecteur. Elle combine les pistes compatibles en MP4 ou WebM. Les flux SABR et les sous-titres YouTube ne sont pas pris en charge.

## Compilation

Android 10 ou plus récent est requis pour utiliser l’application. Pour compiler, installe le JDK 17, le SDK Android 35 et les Build Tools 35.0.0. Ouvre le projet dans Android Studio ou exécute `gradlew.bat assembleDebug` sur Windows et `./gradlew assembleDebug` sur macOS ou Linux.

L’APK de compilation se trouve dans `app/build/outputs/apk/debug/`. L’APK testé est disponible dans les releases du dépôt.
