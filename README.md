# Clideo

Application Android pour détecter une vidéo pendant la lecture et l’enregistrer sur le téléphone.

## Utilisation

1. Dans **Naviguer**, tape le nom d’un site, des mots-clés ou une adresse. Les mots-clés ouvrent une recherche Google dans Clideo. Ouvre le résultat de ton choix puis lance la vidéo.
2. Touche **Télécharger la vidéo**. Choisis la résolution parmi celles que le lecteur expose. Certains lecteurs ne proposent qu’une seule qualité ou une résolution inconnue.
3. Touche **Télécharger**. Deux vidéos peuvent être téléchargées en parallèle, même si tu passes à une autre appli. Les suivantes attendent leur tour. Chaque flux HLS récupère jusqu’à cinq segments en parallèle.
4. Dans l’onglet **Téléchargements**, touche la vidéo pour la lire hors ligne dans Clideo. Les fichiers restent aussi accessibles dans **Mes fichiers → Téléchargements → Video Android**.

Dans **Naviguer**, **Visionner la vidéo** ouvre un flux détecté dans le lecteur de Clideo,
avec la même interface que pour un téléchargement. La lecture en ligne charge des données
en avance : environ 3,5 secondes avant le démarrage et jusqu’à une minute pendant la lecture,
dans la limite du tampon et de la connexion. Les vidéos compatibles MP4, WebM et HLS sont lues
directement. Une publicité intégrée au flux peut rester visible.

Le **Bloqueur de pubs** agit sur les requêtes vers les domaines publicitaires et les fenêtres
du navigateur intégré. Il utilise un filtre embarqué et actualise la liste
[HaGeZi Light](https://github.com/hagezi/dns-blocklists#light). Si un site ne démarre plus,
ouvre **Bloqueur de pubs → Désactiver ici** pour ce site.

Sur une page de saison Anime-Sama, **Télécharger des épisodes** permet de sélectionner plusieurs épisodes à la fois et de fixer une résolution maximale pour le lot. Tu peux changer d’onglet pendant la détection. Si tu quittes l’application, elle reprend quand tu reviens et les transferts déjà lancés continuent en arrière-plan.

Glisse vers la gauche ou la droite pour parcourir les onglets. Dans **Téléchargements**, touche **Sélectionner** ou fais un appui long sur une vidéo pour en déplacer ou en supprimer plusieurs à la fois.

La barre verte dans **Téléchargements** indique la progression de lecture. Touche une vidéo pour la reprendre à la dernière position enregistrée. Les vidéos terminées portent la mention **Vu**. Leur menu **⋮** permet aussi de les marquer comme vues ou de réinitialiser leur progression.

Dans **Transferts**, suis la progression et mets chaque téléchargement en pause, reprends-le ou annule-le. Dans la bibliothèque, le menu **⋮** permet aussi de supprimer une vidéo et ses sous-titres associés après confirmation.

Dans le lecteur, touche **Plein écran** pour passer en paysage. Tape deux fois à gauche ou à droite pour reculer ou avancer de cinq secondes. Touche l’image pour afficher les commandes et régler la vitesse.

Dans **Téléchargements**, touche **+ Dossier** pour créer un dossier, puis utilise le menu **⋮** d’une vidéo pour la déplacer. Les dossiers servent à ranger les vidéos dans Clideo.

Les sous-titres incrustés restent dans l’image. Les fichiers VTT et SRT détectés peuvent être enregistrés à côté de la vidéo. Clideo peut détecter les MP4, WebM et listes HLS chargés par les lecteurs, y compris certaines adresses sans extension. Le téléchargement HLS à la demande prend en charge les segments MPEG-TS ou MP4 fragmentés, les plages d’octets et les pistes audio et vidéo séparées lorsque les deux sont en MP4 fragmenté. Les sous-titres HLS séparés ne sont pas intégrés automatiquement. La vidéo doit être accessible en HTTPS. Les flux protégés, le direct et le téléchargement DASH ne sont pas pris en charge.

Sur une page vidéo YouTube, lance la lecture, attends la fin de la publicité si nécessaire, puis touche **Télécharger la vidéo**. L’intégration est expérimentale : elle utilise les pistes complètes non protégées déjà exposées par le lecteur. Elle combine les pistes compatibles en MP4 ou WebM. Les flux SABR et les sous-titres YouTube ne sont pas pris en charge.

## Recherche de titres téléchargeables

Dans **Naviguer**, touche **Trouver un film ou une série**. Saisis un titre, avec ou sans année.
Le champ de langue audio est facultatif. Par exemple, recherche **Nosferatu**, **La Nuit des
morts-vivants** ou **The General**. L’index reconnaît certaines variantes de titre et petites fautes.

La recherche consulte l’index intégré et peut chercher des longs métrages signalés comme complets
sur Wikimedia Commons, ainsi que des films et épisodes des collections d’Internet Archive.
Avant d’afficher un résultat, Clideo lit les premiers octets du fichier
pour vérifier l’accès direct, le format MP4 ou WebM et la taille. La fiche indique la durée, la
résolution et ce qu’on sait de l’audio. Une langue renseignée exclut les pistes dont la langue est inconnue.

**Télécharger gratuitement** ajoute le fichier aux transferts Clideo. Le résultat indique la source
et la version vérifiée. Plusieurs versions peuvent apparaître pour un même titre.

Depuis un autre navigateur, **Partager → Clideo** ouvre la page de lecture dans le navigateur intégré.
Lance la vidéo, puis touche **Télécharger la vidéo** si Clideo peut enregistrer le fichier ou le flux détecté.

## Compilation

Android 10 ou plus récent est requis pour utiliser l’application. Pour compiler, installe le JDK 17, le SDK Android 35 et les Build Tools 35.0.0. Ouvre le projet dans Android Studio ou exécute `gradlew.bat assembleDebug` sur Windows et `./gradlew assembleDebug` sur macOS ou Linux.

L’APK de compilation se trouve dans `app/build/outputs/apk/debug/`. L’APK testé est disponible dans les releases du dépôt.

Pour tester une version locale à côté du Clideo déjà installé, exécute
`gradlew.bat assemblePreview` sur Windows ou `./gradlew assemblePreview` sur macOS ou Linux.
L’APK `app/build/outputs/apk/preview/app-preview.apk` s’installe sous le nom **Clideo Test**
et utilise ses propres réglages.
