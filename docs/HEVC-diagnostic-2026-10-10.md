# Diagnostic HEVC — 10 octobre 2026

## Retour arrière demandé après ces essais

L'utilisateur a confirmé le retour au débit HEVC fixe, sans ajustement
automatique et sans nouvelle limitation des images. La boucle de feedback
du débit et la réserve des images en cours d'encodage ont été retirées.
L'admission conserve uniquement le seuil anti-dérive de la file TS qui
existait auparavant ; le mode CBR classique reste prioritaire, sans
préférer CBR-FD. Les corrections de l'horloge audio et du démarrage PCR,
les statistiques corrigées et les réglages enregistrés sont conservés.
Les résultats ci-dessous décrivent la version expérimentale antérieure
à ce retour arrière, et non le fonctionnement actuel.

## État

Le défaut de cadence à faible débit n'est pas résolu. Aucun changement de
production ni installation supplémentaire pendant cette série de tests.
TS et PTT étaient arrêtés. Les sondes utilisent une Surface EGL directement
alimentée par une mire, sans caméra, film, audio ni sortie réseau.

## Dernier essai avec le film

Configuration : 1280 × 720, 20 ips, vidéo 270 000 bit/s, audio AAC mono
24 000 bit/s à 24 kHz, TS 413 666 bit/s, PTS–PCR 3 000 ms.
Version installée : régulateur CBR avec remontée du débit corrigée, 108 tests.

Sur le relevé de 76 secondes : 109 images non admises avant encodage.
PTS–PCR minimal mesuré à l'émission : +522 ms. La régulation descend bien
jusqu'à 54 000 bit/s puis remonte dans les passages simples, mais les scènes
complexes produisent encore plus de 600 kbit/s avec une cadence de 6 à 9 ips.
La protection de la file TS évite des retards supplémentaires, au prix de
sauts d'images. Ce n'est pas une correction de la compression du codec.

## Essais indépendants du transport

Codec matériel : `c2.exynos.hevc.encoder`. Surface 720p à 20 ips, GOP 2 s.
La mire change les couleurs de blocs à chaque image : elle est volontairement
difficile et ne représente pas directement la qualité visuelle d'un film.

| Mire / mode demandé | Cible | Résultat observé |
| --- | --- | --- |
| Blocs 32 px / CBR | 270 kbit/s | 20 ips, environ 1,23 Mbit/s, QP moyen 45 |
| Blocs 32 px / VBR | 270 kbit/s | 20 ips, environ 1,28 Mbit/s, QP moyen 44 |
| Blocs 32 px / CBR-FD | 270 kbit/s | Après démarrage, 4 ips, environ 245 kbit/s |
| Blocs 128 px / CBR | 54 kbit/s | 20 ips, 218–234 kbit/s, QP moyen 45 |
| Blocs 128 px / CBR | 270 kbit/s | 20 ips, 230–249 kbit/s, QP moyen 39–45 |
| Blocs 128 px / CBR | 2 Mbit/s | 20 ips, 324–339 kbit/s, QP moyen 0 |

La réponse au débit existe donc, mais la mire difficile reste au-dessus de
la cible lorsque toutes les images sont conservées.

Bornes QP : le codec annonce `qp-bounds`. Les valeurs demandées apparaissent
dans le format de sortie, mais le QP moyen observé reste 45 avec un minimum
demandé de 48, y compris au démarrage avec les minima I/P/B et le minimum
global renseignés. Un essai des clés fournisseur annoncées I/P-minQP à 48
en cours de session reflète également la nouvelle valeur sans réduction
mesurée du débit. Ne pas ajouter ces paramètres en production comme correctif
sans démonstration de leur efficacité.

Le codec logiciel `c2.android.hevc.encoder` n'a pas plafonné la mire 32 px
à 270 kbit/s non plus : environ 1,56–1,60 Mbit/s une fois lancé. Ces sondes
ne justifient donc pas un basculement automatique vers l'encodeur logiciel.

## Attention aux enums

Ne pas identifier le mode de débit à partir du seul champ `bitrate-mode`
du format de sortie. Les valeurs internes Codec2 diffèrent de celles de
MediaCodecInfo ; un champ hérité peut être exposé dans le format.
Les valeurs internes C2 sont CBR sans suppression = 1, CBR avec suppression = 0,
VBR sans suppression = 3. Les valeurs publiques sont respectivement 2, 3, 1.
La précédente conclusion « le Pixel remplace le CBR par du VBR » n'était
donc pas établie et a été corrigée dans les journaux et auprès de l'utilisateur.

## Sources techniques

- [Enum Codec2](https://android.googlesource.com/platform/frameworks/av/+/master/media/codec2/core/include/C2Config.h)
- [Mappage MediaFormat / Codec2](https://android.googlesource.com/platform/frameworks/av/+/master/media/codec2/sfplugin/CCodecConfig.cpp)
- [API MediaCodec](https://developer.android.com/reference/android/media/MediaCodec)

## Sondes temporaires

Java : `app/build/diagnostics/CodecRateBenchmark.java` et `CodecDiagnostic.java`.
Ces fichiers de diagnostic sous build seront perdus après un nettoyage.
Compilation `javac --release 17`, puis D8 et lancement `app_process` sur le
téléphone. Paramètres de CodecRateBenchmark : minimum QP, mode public,
nom du codec, débit en bit/s, taille du bloc de mire en pixels.

Pas de suppression d'images compressées : cela pourrait briser les références
HEVC. Tout éventuel prétraitement qui réduit les détails, ou changement de
résolution/cadence, doit être explicite et ne doit pas modifier silencieusement
les réglages choisis par l'utilisateur.
