# lequipe-android-tv

Application Android TV / Fire TV **non officielle** pour regarder L'Équipe sur sa télé :

- **la chaîne L'Équipe en direct**, avec retour en arrière jusqu'à 4 h ;
- **tous les flux L'Équipe Live** gratuits (Live 1 à 8, multiplex, événements),
  qui apparaissent automatiquement quand ils sont à l'antenne ;
- **les replays** récents de la chaîne.

Les contenus viennent du compte Dailymotion public `lachainelequipe` et de l'API
éditoriale de L'Équipe (flux HLS jusqu'en 1080p, sans DRM, réservés à la France).
Les contenus payants (abonnés L'Équipe Live, Eurosport, Ligue 1…) ne sont pas proposés.

> Projet personnel, sans lien avec L'Équipe ni Dailymotion. Les noms et logos
> appartiennent à leurs propriétaires respectifs.

## Télécharger

Le APK prêt à installer est disponible dans les
[Releases](https://github.com/fodzal/lequipe-android-tv/releases) (`EquipeTV.apk`).

## Compiler

Prérequis : JDK 17 et le SDK Android (chemin dans `local.properties`).


    ./gradlew assembleRelease
    # -> app/build/outputs/apk/release/app-release.apk (copie dans dist/EquipeTV.apk)

## Installer sur le Fire TV

Sur Android TV, n'importe quelle méthode de sideload convient (clé USB, appli « Downloader », `adb`). Sur Fire TV :

1. Fire TV : Paramètres > Ma Fire TV > Options pour les développeurs >
   **Débogage ADB : activé** (et « Applis de sources inconnues » si demandé).
   Si le menu n'apparaît pas : Paramètres > Ma Fire TV > À propos, cliquer 7 fois sur le nom de l'appareil.
2. Relever l'adresse IP : Paramètres > Ma Fire TV > À propos > Réseau.
3. Depuis le PC :

       adb connect <IP_DU_FIRE_TV>:5555     # accepter la demande sur la TV
       adb install -r EquipeTV.apk         # ou dist/EquipeTV.apk si compilé soi-même

## Utilisation

- Accueil : « En direct » puis « Replays récents » (chargement continu en descendant).
- Lecteur : OK = pause / commandes ; sur un direct, haut/bas (ou CH+/CH-) = chaîne suivante/précédente.
- Se déplacer : gauche/droite (ou ◀◀/▶▶) font glisser la barre ; le pas grandit tant
  qu'on insiste (10 s → 30 s → 1 min → 2 min → 5 min → 10 min), et le déplacement est
  validé après 1 s sans appui (ou avec OK). Sur la chaîne L'Équipe, on peut remonter
  jusqu'à 4 h en arrière.
- Direct : l'heure réelle de l'image et le retard sur le direct s'affichent en haut à
  droite ; touche ≡ (menu) = retour au direct.
- Après une coupure (retour à l'accueil, flux expiré), la lecture reprend au même endroit.
- Coupure réseau : nouvel essai après 2 s, 5 s puis 10 s ; ensuite, OK pour réessayer.
- Fin d'un direct : un panneau « Ce direct est terminé » propose la chaîne L'Équipe
  (choisie automatiquement au bout de 10 s si on ne touche à rien), le direct suivant
  ou le retour à l'accueil.
- La liste des directs est rechargée toutes les 2 min (accueil et zapping) : les
  directs terminés disparaissent, les nouveaux apparaissent et sont annoncés dans le
  lecteur.

## Directs L'Équipe Live : comment ça marche

Les directs L'Équipe sont annoncés par l'API éditoriale de L'Équipe
(`platform=android`, comme l'app mobile — méthode du plugin Kodi
Catch-up-TV-and-More). Deux cas :

- **Chaînes Live 1-8 et événements "live-N"** : servies par le CDN easybroadcast
  (Bunny), actuellement **ouvertes, sans jeton ni compte** (vérifié le 12/12/2026 :
  playlists et segments 1080p répondent 200 en accès anonyme). L'Équipe peut
  refermer ce CDN à tout moment ; au 12/12, générer le jeton du site exige un
  compte et un captcha, ce que l'app ne fait pas.
- **Directs Dailymotion privés** (identifiants « k… ») : joués en se présentant
  comme le lecteur incorporé de lequipe.fr (en-têtes embedder/Referer).
  Non garanti, susceptible de cesser de fonctionner.

Les contenus payants (Eurosport, Ligue 1, abonnés L'Équipe Live : `access.level`
différent de 0, DRM) sont exclus.
Pour en ajouter d'autres, mettre leurs identifiants Dailymotion (`x…`) dans
`app/src/main/res/values/channels.xml`, puis recompiler.
Les contenus payants ou soumis à DRM ne sont pas lisibles dans l'app.

## Licence et responsabilité

Code fourni tel quel, sans garantie. Chacun reste responsable de l'usage qu'il en
fait au regard des conditions d'utilisation de L'Équipe et de Dailymotion.
