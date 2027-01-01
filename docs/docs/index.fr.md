# Documentation kadre

`kadre` est un contrat de fenêtrage Kotlin Multiplatform pour l’écosystème
Graphiks. Il expose des handles de surface natifs et des événements d’entrée
sans imposer Vulkan, Metal, D3D12, WebGPU ou un renderer logiciel.

## Statut actuel

Le projet est en incubation. Au contrat portable et au backend headless
déterministe s’ajoutent de vrais backends JVM pour AppKit sur macOS, Win32 sur
Windows et Wayland sur Linux. Les limites de chaque backend sont documentées ;
les capacités restent absentes ou volontairement non revendiquées tant qu’elles
ne sont pas appliquées, et les erreurs de requête sont typées.

## Cibles prises en charge

- JVM (Java 25)
- Android (minSdk 24)
- iOS arm64
- iOS Simulator arm64

## Commandes de développement local

À exécuter depuis la racine du dépôt :

```bash
./gradlew :kadre:jvmTest
./gradlew :kadre-wayland:test
./gradlew build
./gradlew :docs:embedDokkaIntoMkDocs
```

## Aperçu Wayland

`kadre-wayland` crée des fenêtres `xdg_toplevel` et publie
`NativeSurface.Wayland` après le premier `configure`. Il gère `Poll`, `Wait` et
`WaitUntil`, les entrées du seat, les outputs multiples et la perte explicite de
surface à la déconnexion. `WindowAttributes.appId` contrôle le `app_id` Wayland ;
sa valeur vide par défaut le laisse non défini.

Cette première version fixe l’échelle à 1 et n’applique pas encore `visible`,
`decorations` ou `level`. Le hotplug des écrans est suivi sous Wayland : les
outputs sont ajoutés, modifiés et retirés à chaud avec des identités de
moniteur stables. Le contrat portable définit les notifications `DisplayEvent`
de changement de topologie avec identité stable `MonitorId` et lectures
immuables `MonitorSnapshot`, délivrées via `Application.onDeviceEvent`. Les
backends headless et Wayland délivrent ces événements et revendiquent
`Capability.DISPLAY_HOTPLUG` avec des identités de moniteur non nulles.
 L’identité logique des
touches et le texte nécessitent des bindings xkbcommon pas encore exposés. Le
CHANGELOG détaille les limites et le README décrit le preview Docker/VNC ainsi
que les scénarios natifs de vivacité. Un `activateOnShow = false` explicite
rapporte `Unsupported` à la création, avant toute création de ressource native :
Wayland laisse l’activation au compositeur.

## Attributs de création sur AppKit, Win32 et Wayland

Aucun des backends AppKit, Win32 et Wayland n’ignore silencieusement
`WindowAttributes.appId` ni `WindowAttributes.activateOnShow`. Wayland applique un
`appId` non vide comme `app_id` du toplevel et refuse un `activateOnShow = false`
explicite ; AppKit honore `activateOnShow = false` (la fenêtre est affichée sans
devenir la fenêtre clé) et refuse un `appId` non vide ; Win32 refuse à la fois un
`appId` non vide et un `activateOnShow = false` explicite. Chaque refus est un
`RequestError.Unsupported` rapporté à la création, avant toute création de
ressource native. Les valeurs par défaut — `appId` vide, `activateOnShow = true` —
sont acceptées partout. Le backend headless déterministe accepte tous les
attributs et est hors de cette décision.

## Guide consommateur AppKit

Vous construisez une application macOS avec `kadre-appkit` ? Le
[guide consommateur AppKit](appkit-guide.md) couvre les coordonnées et le dépôt de
snapshots, les deux flags JVM requis au démarrage, un exemple compilé avec une fenêtre
de jeu et une fenêtre de debug, ainsi que les garanties de livraison et les limites
actuelles du backend. Les contributeurs vérifient le backend avec
`./gradlew :kadre-appkit:test`.

## Guide consommateur Win32

Vous construisez une application Windows avec `kadre-win32` ? Le
[guide consommateur Win32](win32-guide.md) couvre la publication et le
démarrage JVM, la matrice exacte des capacités, un exemple compilé à deux
fenêtres, le routage redraw/surface par `WindowId`, le suspend/resume et les
limites qui nécessitent encore une validation matérielle manuelle. Les
contributeurs exécutent `./gradlew :kadre-win32:test` et définissent
`KADRE_WIN32_INTEGRATION=1` pour les scénarios processus sur HWND possédés.

## Référence API

La référence API est générée avec Dokka puis intégrée dans ce site MkDocs.
Après `./gradlew :docs:embedDokkaIntoMkDocs`, vous pouvez consulter les pages
API générées en local ou via le site publié :
<https://graphiks-org.github.io/kadre/>.

## Liens du projet

- Dépôt : <https://github.com/Graphiks-org/kadre>
- Site de documentation : <https://graphiks-org.github.io/kadre/>
- Guide de contribution : [CONTRIBUTING.md](https://github.com/Graphiks-org/kadre/blob/master/CONTRIBUTING.md)
- Support : [SUPPORT.fr.md](https://github.com/Graphiks-org/kadre/blob/master/SUPPORT.fr.md)
