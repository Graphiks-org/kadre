# Guide consommateur Win32

`kadre-win32` est le backend JVM pour les surfaces HWND Windows possédées. Il
expose le chrome des fenêtres, la topologie des écrans, le clavier, le pointeur,
le curseur, le verrouillage du pointeur et les manettes XInput standard sans
choisir d’API de rendu.

Cette page décrit l’enveloppe consommateur actuelle. Une capacité déclarée n’est
pas une certification matérielle : les limites ci-dessous distinguent la
couverture automatisée de la validation manuelle des périphériques, dispositions
clavier, IME et moniteurs.

## Runtime et publication

Utilisez JDK 25 sous Windows et ajoutez le backend à un build Kotlin DSL :

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}
```

```kotlin
dependencies {
    implementation("org.graphiks:kadre-win32:1.0.0-SNAPSHOT")
}
```

Le dépôt de snapshots est nécessaire tant que le runtime transitif
`org.graphiks.kffi:win32` résout depuis la ligne de snapshots. Une release
nécessite d’abord une release de KFFI. Remplacez `1.0.0-SNAPSHOT` par la version
retenue pour consommer une release publiée.

Démarrez Java avec `--enable-native-access=ALL-UNNAMED` ; KFFI utilise l’API
Foreign Function and Memory. Win32 n’utilise pas le flag AppKit
`-XstartOnFirstThread`. Créez et exécutez chaque boucle d’événements sur le même
thread. `anyThread=true` est refusé, un appel imbriqué sur une boucle déjà active
est refusé, et `close()` est idempotent et réveille une boucle bloquée depuis un
autre thread.

```kotlin
public fun main(): Unit {
    val toolkit = Win32Toolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit))
    } finally {
        loop.close()
    }
}
```

## Matrice de capacités

`Win32Toolkit.supports` déclare exactement cet ensemble. Les propriétés
optionnelles de `Window` restent la vérification API faisant autorité ; l’énumération
fournit le diagnostic synthétique.

| Capacité | Déclarée | Contrat consommateur et limite actuelle |
| --- | --- | --- |
| `WINDOW_CHROME` | Oui | Titre, visibilité, état redimensionnable, décorations et niveau d’empilement des fenêtres possédées. |
| `WINDOW_POSITION` | Oui | Positionnement programmatique du cadre externe en coordonnées logiques. |
| `DECORATIONS` | Oui | Mise à jour runtime des styles décoré/redimensionnable avec préservation de la taille cliente. |
| `DISPLAY_TOPOLOGY` | Oui | Moniteurs et modes vidéo immuables en lecture seule ; les moniteurs initiaux sont disponibles dans `onStart`. `Monitor.bounds` est calculé pour les topologies à échelle uniforme et reste `null` en DPI mixte ; `Monitor.boundsPx` est rempli pour toute topologie, DPI mixte inclus, depuis les rectangles physiques natifs. |
| `DISPLAY_HOTPLUG` | Oui | Événements `DisplayEvent` avec snapshots immuables frais et identifiants de moniteur non nuls locaux au processus. Le débranchement/rebranchement physique n’est pas certifié. |
| `KEYBOARD` | Oui | Identité physique par scan code et traduction logique depuis la disposition active. Le comportement AZERTY, AltGr et touches mortes est certifié contre un champ de texte Windows témoin par un scénario natif opt-in ; une passe avec clavier physique reste manuelle. |
| `POINTER` | Oui | Déplacement, boutons, entrée/sortie, capture de glisser et défilement ligne/pixel. |
| `EXCLUSIVE_FULLSCREEN` | Oui | Entrée et sortie du mode exclusif sur l’écran et le mode natif demandés : résolution par lectures seules, refus avant toute capture des écrans inconnus et des modes indisponibles ou ambigus, restauration du mode d’affichage, du placement, des styles, de la visibilité et de l’empilement à la sortie ; les nettoyages incomplets restent possédés et sont réessayés par la boucle avant tout nouveau travail. La création exclusif exige une fenêtre visible et un basculement direct borderless ↔ exclusif est refusé. La certification matérielle réelle passe par un scenario natif opt-in séparé. |
| `POINTER_LOCK` | Oui | Confinement du curseur par propriétaire et mouvement brut au premier plan avec restauration focus/fermeture. La certification interactive est un opt-in explicite séparé. |
| `CURSOR_ICON` | Oui | Icônes système et visibilité du curseur indépendantes par fenêtre. |
| `CURSOR_POSITION` | Oui | Positionnement physique dans l’écran virtuel avec validation du clip et relecture exacte position/clip. Le déplacement réel nécessite un opt-in explicite ; le pointer lock interactif reste séparé. |
| `EXTERNAL_SURFACE` | **Non** | L’adoption d’un HWND existant ou d’une autre surface externe rapporte `Unsupported`. |
| `GAMEPAD` | Oui | Manettes XInput standard, snapshots initiaux, identifiants portables et réveils de boucle. Le rumble est non supporté ; la connexion/reconnexion physique n’est pas certifiée. |
| `TOUCH` | **Non** | Le tactile n’est pas délivré. |

`ALWAYS_ON_TOP` dispose d’une lecture native du topmost. `ALWAYS_ON_BOTTOM` est
appliqué comme une requête de Z-order bas et vérifié seulement contre l’état
topmost restant ; le backend ne relit pas de flag bottom persistant.

Le fullscreen borderless n’a pas de valeur d’énumération séparée. Il est implémenté
comme une transition manuelle sur les bornes du moniteur courant, en préservant le
HWND et la surface puis en restaurant placement, styles, visibilité et empilement.
Win32 accepte les fenêtres cachées et à taille fixe pour ce chemin borderless. Le
fullscreen exclusif est câblé sur les services KFFI réels (bail de mode d’affichage et
bail de présentation HWND) : une requête résout un écran courant et un mode natif
énuméré par lectures seules, refuse avant toute capture les écrans inconnus et les
modes indisponibles ou ambigus, présente la fenêtre possédée sur l’écran choisi et
restaure à la sortie le mode d’affichage, le placement, les styles, la visibilité et
l’empilement d’ouverture. Un nettoyage incomplet reste possédé et la boucle le
réessaie avant tout nouveau travail fullscreen.

### Attributs de création qui ne sont pas des garanties Win32

- `visible` vaut `false` par défaut ; montrez une fenêtre lorsque sa première image
  est prête, ou acceptez le flash initial possible avec `visible=true`.
- Un `appId` non vide rapporte `Unsupported` à la création, avant toute création
  de ressource native.
- Un `activateOnShow = false` explicite rapporte `Unsupported` à la création,
  avant toute création de ressource native ; la valeur par défaut `true` est
  acceptée et l’affichage conserve son comportement d’activation par défaut.
- `surfaceRequirements` n’est actuellement pas consommé par le backend Win32.
- `createWindow(target, attributes)` pour une surface externe rapporte
  `Unsupported`.

## État multi-fenêtres et redraw

Cléez chaque valeur par fenêtre avec son `WindowId` : registre, surface native,
taille drawable, ressources du renderer et état fullscreen. N’utilisez jamais
l’ordre d’énumération des HWND ou un index de liste comme identité portable.

```kotlin
    override fun onStart(host: ApplicationHost) {
        println("pointer lock available: ${toolkit.supports(Capability.POINTER_LOCK)}")

        val game = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
            ),
        ).getOrThrow()
        gameId = game.id
        windows[game.id] = game

        val debug = host.createWindow(
            WindowAttributes(
                title = "kadre Win32 guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
            ),
        ).getOrThrow()
        windows[debug.id] = debug
        debug.chrome?.setPosition(LogicalPosition(40.0, 40.0))?.getOrThrow()

        host.controlFlow = ControlFlow.Wait
    }
```

Routez chaque callback par son `WindowId`. `SurfaceEvent.Created` publie le handle
et la géométrie drawable initiale, `Resized` remplace la taille drawable et `Lost`
invalide les ressources construites depuis l’ancien handle.

```kotlin
    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        val ownedWindow = windows[window] ?: return
        when (event) {
            is WindowEvent.Surface -> when (val surfaceEvent = event.event) {
                is SurfaceEvent.Created -> {
                    surfaces[window] = surfaceEvent.surface
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                is SurfaceEvent.Resized -> {
                    drawableSizes[window] = surfaceEvent.sizePx
                }

                SurfaceEvent.Lost -> {
                    surfaces.remove(window)
                    drawableSizes.remove(window)
                    windows.remove(window)
                    if (window == gameId) closeRequested = true
                }
            }

            WindowEvent.RedrawRequested -> render(window)

            WindowEvent.CloseRequested -> {
                if (window == gameId) closeRequested = true
                ownedWindow.close()
            }

            else -> Unit
        }
    }
```

`requestRedraw()` invalide le HWND possédé et réveille la boucle. Win32 délivre
`WindowEvent.RedrawRequested` depuis le traitement native du paint. La livraison
est par fenêtre et coalescée à au plus un événement par `WindowId` et par tour :
une rafale A/A/B produit un événement pour A et un pour B, sans batch dupliqué ou
mal routé. Le même contrat réveille `Wait` et réveille `WaitUntil` avant une
échéance ultérieure.

```kotlin
    override fun onAboutToWait(host: ApplicationHost) {
        if (closeRequested) {
            host.exit()
            return
        }
        if (!suspended) {
            windows.values.toList().forEach(Window::requestRedraw)
        }
    }

    override fun onSuspended(host: ApplicationHost) {
        // Rendering while suspended is consumer policy on Win32, not backend suppression.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        suspended = false
    }
```

Lisez `SurfaceHost.current` à chaque image. `sizePx` est la taille drawable en
pixels physiques, `sizeLogical` la taille logique et `scale` l’échelle DPI
courante. L’acquisition du drawable, le rendu D3D12/Vulkan, le vsync, la
présentation et la perte de device GPU restent sous la responsabilité du renderer.
La fonction `render` du snippet compilé est volontairement seulement un placeholder.

La fermeture est idempotente. Les requêtes effectuées après close via les contrôles
chrome, curseur ou pointer-lock conservés rapportent `RequestError.Invalid` ; la
perte finale de surface est délivrée avant `onExit`, et aucun callback de fenêtre
n’arrive après `onExit`.

## Suspend et resume

Win32 combine l’état `WS_VISIBLE` et DWM `DWMWA_CLOAKED` de tous les HWND possédés :

- `onSuspended` est délivré lorsqu’aucun HWND possédé n’est à la fois visible et
  non cloaké.
- `onResumed` est délivré lorsqu’au moins un HWND possédé devient visible et non
  cloaké après une suspension.
- L’agrégat initial est échantillonné après `onStart`. Exactement un `onSuspended`
  initial est mis en file si aucun HWND n’est éligible ; aucun `onResumed` initial
  ou terminal synthétique n’est fabriqué.
- Les notifications power et le focus intra-application ne sont pas des entrées.
  La suspension machine n’est pas assimilée à une occlusion de fenêtre.
- Les edges réels sont délivrés FIFO sur le thread de la boucle. L’ordre terminal
  est pertes finales fenêtre/surface, edges réels pendants, puis `onExit`.

Le rendu pendant la suspension est une politique consommateur. Le backend ne
supprime pas l’appel de rendu ; l’exemple conditionne son propre renderer
placeholder avec le flag `suspended` global à l’application. La couverture
automatisée utilise des HWND possédés et un cloaking simulé, pas de vraies
transitions power ou cloaking.

## Limites displays et entrées

Les snapshots d’écrans et les inventaires de modes sont en lecture seule. La
jointure d’identité QDC/GDI canonique et la coalescence des notifications sont
couvertes avec des HWND possédés et des notifications simulées ; le
débranchement/rebranchement physique, les transitions ABA non observées et les
bounds logiques multi-DPI ne sont pas certifiés, et `Monitor.bounds` multi-DPI
reste `null`, tandis que `Monitor.boundsPx` reste rempli depuis les rectangles
physiques natifs (la certification réelle multi-écrans et DPI mixte demeure
manuelle).

Le texte clavier est commité via un receiver TSF par fenêtre. Le preedit n’est pas
émis comme texte commité et la composition est annulée à la perte de focus ou à la
fermeture. Les raccourcis Ctrl, Alt et Win n’émettent pas de `Text` ; le writeback
accepté du document est préservé et la saisie imprimeurable avec AltGr (Alt droit)
reste autorisée. Le comportement réel des modificateurs et des IME, y compris le
placement des candidats, reste une validation manuelle. La traduction des touches logiques
utilise la disposition active ; le scénario opt-in `azerty-layout` certifie les rangées
AZERTY, les chiffres avec Shift, les combinaisons AltGr et la composition des touches
mortes contre un champ de texte Windows témoin sous la disposition fr-FR de la session,
sans lettre dupliquée ou perdue ; une passe avec clavier physique reste manuelle.

Les icônes et la visibilité du curseur sont par fenêtre.
`CursorControl.setPosition` accepte une `PhysicalPosition` dans les coordonnées
physiques globales de l’écran virtuel. Une position hors du clip courant est refusée
avant `SetCursorPos` ; le succès exige la relecture exacte de la position et un clip
inchangé, sans libérer ni réécrire le confinement du pointer lock. Le scénario natif
réversible déplace le curseur d’un pixel et restaure sa position initiale dans
`finally` ; il nécessite l’opt-in séparé `KADRE_WIN32_CURSOR_POSITION_NATIVE=1`.
Le pointer lock est déclaré, mais son scénario interactif raw-input/confinement
nécessite l’autre opt-in `KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1`. Le
repositionnement du curseur pendant un pointer lock actif est certifié par le
scenario séparé `pointer-lock-cursor-reposition`, qui nécessite les deux opt-ins
interactifs plus `KADRE_WIN32_CURSOR_POSITION_NATIVE=1` car il déplace le vrai
curseur : les déplacements dans le clip sont relus exactement et conservent le
clip de confinement et la possession du verrou, un déplacement hors clip est refusé
avant toute écriture native, et le motion brut reste possédé ensuite. Le mapping
XInput standard couvre 16 boutons et 6 axes ; les sous-types non standard sont ignorés, le
rumble est non supporté et la connexion/reconnexion d’une manette physique n’est pas
déclarée validée.

## Vérification

Exécutez les checks JVM et Win32 complets sous Windows avec le gate natif activé :

```bash
export KADRE_WIN32_INTEGRATION=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
unset KADRE_WIN32_EXCLUSIVE_NATIVE
./gradlew :kadre-win32:check :kadre:jvmTest
```

Le scénario réversible de positionnement du curseur est un opt-in explicite séparé,
car il déplace le curseur global d’un pixel. Il restaure la position initiale dans
`finally` et n’active pas le pointer lock :

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_CURSOR_POSITION_NATIVE=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
./gradlew :kadre-win32:win32Cursor -Pwin32CursorScenario=cursor-position
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
```

Le scenario de smoke test D3D12 réel du plein écran exclusif est un opt-in explicite séparé,
car il change le vrai mode d’affichage du moniteur cible et le restaure. Il refuse un écran
inconnu et un mode indisponible avant toute capture, ouvre une vraie swapchain D3D12 sur le
HWND possédé, entre en plein écran exclusif sur un mode natif énuméré non ambigu, vérifie le
mode d’affichage appliqué et la sortie DXGI de la swapchain, redimensionne et présente la
swapchain sur le moniteur exclusif avec une relecture de frame effacée exacte au pixel près,
sort, et prouve que les modes d’affichage et l’état de la fenêtre reviennent au baseline
exact, revérifié une fois de plus après la sortie de la boucle :

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_EXCLUSIVE_NATIVE=1
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
./gradlew :kadre-win32:win32ExclusiveD3D12 -Pwin32ExclusiveD3D12Scenario=exclusive-d3d12-roundtrip
unset KADRE_WIN32_EXCLUSIVE_NATIVE
```

Chaque étape imprime une ligne `PROOF` ; le code de sortie du processus est non nul quand un
contrôle échoue ou quand les modes d’affichage diffèrent du baseline après l’exécution. Les
exécutions routines ne le lancent jamais.

Les scenarios interactifs de pointer lock prennent la fenêtre au premier plan et
confinent le vrai curseur, puis restaurent la fenêtre au premier plan initiale, la
position du curseur, le handle du curseur et le clip. Le scenario de
repositionnement sous verrou déplace en plus le vrai curseur, il nécessite donc
l’opt-in de positionnement aussi :

```bash
export KADRE_WIN32_INTEGRATION=1
export KADRE_WIN32_POINTER_LOCK_INTERACTIVE=1
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
./gradlew :kadre-win32:win32PointerLock -Pwin32PointerLockScenario=pointer-lock-state

export KADRE_WIN32_CURSOR_POSITION_NATIVE=1
./gradlew :kadre-win32:win32PointerLock -Pwin32PointerLockScenario=pointer-lock-cursor-reposition
unset KADRE_WIN32_POINTER_LOCK_INTERACTIVE
unset KADRE_WIN32_CURSOR_POSITION_NATIVE
```

Exécutez un scénario consommateur public à la fois :

```bash
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=poll-redraw
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=wait-redraw
./gradlew :kadre-win32:win32Conformance -Pwin32ConformanceScenario=waituntil-redraw
```

Chaque scénario consommateur s’exécute dans un processus frais avec une attente bornée,
un drainage de la sortie et une terminaison de processus vérifiée. Il utilise deux HWND
visibles possédés et les ferme
avant la sortie. Il n’applique ni ne restaure un mode d’affichage, n’active pas de
vrai fullscreen exclusif, ne change pas l’état power/cloaking machine, ne débranche
pas de moniteur et n’utilise pas de manette physique.

Les blocs de code applicatif de cette page sont des extraits verbatim de
`kadre-win32/src/test/kotlin/org/graphiks/kadre/win32/guide/Win32ConsumerGuideSnippet.kt`,
qui compile contre l’API publique avec les warnings traités comme erreurs.
