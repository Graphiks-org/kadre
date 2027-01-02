# Guide consommateur AppKit

Cette page documente l’expérience des consommateurs de `org.graphiks:kadre-appkit`, le
backend macOS de `kadre`. Chaque bloc de code `kotlin` de cette page est un extrait
reproduit à l’identique d’un fichier compilé,
`kadre-appkit/src/test/kotlin/org/graphiks/kadre/appkit/guide/AppKitConsumerGuideSnippet.kt`,
et le dernier bloc de cette page reproduit ce fichier dans son intégralité. Le fichier
compile avec la véritable API publique en traitant les avertissements comme des
erreurs (`:kadre-appkit:compileTestKotlin`) ; aucune tâche Gradle, aucun scénario et
aucun pilote ne l’exécute, et la validation comportementale repose sur les scénarios
natifs cités dans [Vérification](#verification).

La traduction française conserve tous les blocs de code, y compris les commentaires
shell, à l’identique ; seule la prose située entre ces blocs est traduite.

## Coordonnées et dépôts

Le backend AppKit est publié sous le groupe `org.graphiks`, aux côtés du contrat
portable `org.graphiks:kadre` :

```kotlin
dependencies {
    implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
}
```

À l’exécution, il résout aussi les liaisons kffi `org.graphiks.kffi:objc` et
`org.graphiks.kffi:posix` en `1.0.0-SNAPSHOT`. Ces snapshots proviennent du dépôt de
snapshots Sonatype ; un consommateur de snapshots le déclare donc à côté de
`mavenCentral()` — snapshots uniquement, afin qu’une coordonnée publiée ne soit
jamais résolue depuis ce dépôt :

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}
```

La version de développement par défaut est `1.0.0-SNAPSHOT` ; une ligne de release
est sélectionnée avec `-PreleaseVersion=...` et nécessite d’abord une version publiée
de kffi. Ces coordonnées et dépôts proviennent de la configuration de build de ce
dépôt (`settings.gradle.kts`, `kadre-appkit/build.gradle.kts`,
`gradle/libs.versions.toml`).

## Démarrage de la JVM

AppKit conditionne la création des fenêtres au thread principal du processus ; la
JVM doit donc démarrer avec `-XstartOnFirstThread`. Les liaisons kffi passent par
l’API FFM `java.lang.foreign` ; il faut aussi
`--enable-native-access=ALL-UNNAMED` :

```bash
java -XstartOnFirstThread --enable-native-access=ALL-UNNAMED -cp your-app.jar your.MainKt
```

`EventLoop.runBlocking` doit être appelé sur ce même thread principal du processus,
et au plus une boucle d’événements AppKit peut être active par processus : les appels
`runBlocking` imbriqués ou concurrents sont refusés. `runBlocking` libère le verrou
de boucle active à son retour ; une exécution séquentielle avec une nouvelle boucle
peut donc suivre. La fermeture d’une boucle est définitive pour elle — une boucle
fermée ne peut plus s’exécuter. Le point d’entrée ressemble à ceci :

```kotlin
/**
 * Entry point of the guide example. `runBlocking` must run on the process main
 * thread, which is why the JVM starts with `-XstartOnFirstThread`. At most one
 * AppKit event loop may be active per process: nested or concurrent
 * `runBlocking` calls are refused. `runBlocking` releases the active-loop guard
 * when it returns, so a sequential run with a NEW loop may follow; the `finally`
 * here only closes this loop, and a closed loop cannot run again.
 */
fun main() {
    val toolkit = AppKitToolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit, loop))
    } finally {
        loop.close()
    }
}
```

## Un exemple complet : fenêtres de jeu et de débogage

L’exemple crée deux fenêtres dans `Application.onStart` : une fenêtre de jeu avec
`activateOnShow = true`, de sorte que son affichage en fait aussi la fenêtre clé, et
une fenêtre de débogage avec `activateOnShow = false`, affichée sans devenir la
fenêtre clé (un clic natif ultérieur peut encore lui donner le focus). Toutes deux
sont `resizable = true` et `visible = true`, ce que le plein écran Borderless exige :

```kotlin
        // The game window activates on show; the debug window is shown without
        // being made key. Both are resizable and visible, which Borderless
        // fullscreen requires.
        val gameResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdGame = gameResult.getOrNull()
        if (createdGame == null) {
            host.exit()
            return
        }
        gameId = createdGame.id
        windows[createdGame.id] = createdGame

        val debugResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdDebug = debugResult.getOrNull()
        if (createdDebug == null) {
            host.exit()
            return
        }
        windows[createdDebug.id] = createdDebug
```

Chaque événement arrive sous son propre `WindowId` ; le routage se fait donc par
fenêtre, jamais par application, et l’état de chaque fenêtre est conservé sous son
propre identifiant :

```kotlin
    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        // Every event arrives under its own WindowId: route per window, never
        // per application, and keep each window's state under its own id.
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(window, event.event)
            WindowEvent.RedrawRequested -> render(window)
            WindowEvent.CloseRequested -> closeWindow(window)
            is WindowEvent.Focused -> onFocusChanged(window, event.focused)
            is WindowEvent.Key -> onKeyEvent(window, event)
            else -> Unit
        }
    }
```

Les événements du cycle de vie des surfaces définissent les responsabilités du
moteur de rendu pour chaque fenêtre : chaque fenêtre conserve son propre état de
swapchain indexé par son `WindowId`. `SurfaceEvent.Created` construit la swapchain de
cette fenêtre à partir de son handle natif et de la taille de son drawable ;
`SurfaceEvent.Resized` ne redimensionne que la swapchain de cette fenêtre (AppKit
conserve le même `CAMetalLayer` lors des redimensionnements ; le handle n’est donc
pas remplacé), et `SurfaceEvent.Lost` ne libère que la swapchain de cette fenêtre —
à partir de ce callback, `SurfaceHost.current` de cette fenêtre renvoie `null` et
la perte est définitive pour cette fenêtre. Fermer la fenêtre de débogage ne
perturbe donc jamais le rendu de la fenêtre de jeu :

```kotlin
    private fun onSurfaceEvent(window: WindowId, event: SurfaceEvent) {
        // Per-window renderer state: each event updates only the entry of the
        // window it arrives under.
        when (event) {
            is SurfaceEvent.Created -> {
                // Renderer responsibility: build the swapchain of THIS window
                // from its native handle and its drawable size.
                val surface = event.surface
                if (surface is NativeSurface.MetalLayer) {
                    metalLayers[window] = surface
                }
                drawableSizes[window] = event.sizePx
            }
            is SurfaceEvent.Resized -> {
                // Renderer responsibility: resize the swapchain of THIS window
                // to its new drawable size. AppKit keeps the same CAMetalLayer
                // across resizes, so the handle is not replaced.
                drawableSizes[window] = event.sizePx
            }
            SurfaceEvent.Lost -> {
                // Renderer responsibility: release the swapchain of THIS window
                // only. From this callback on, that window's surface.current
                // reads null and the loss is terminal for it; the other window
                // keeps its own state and keeps rendering.
                metalLayers.remove(window)
                drawableSizes.remove(window)
                fullscreenWindows.remove(window)
            }
        }
    }
```

Une même action utilisateur peut néanmoins produire un événement par fenêtre : Cmd-Q
et le délégué de terminaison de l’application provoquent chacun, via l’hôte,
l’envoi d’exactement un `CloseRequested` à chaque fenêtre ouverte. Pour Cmd-Q,
l’événement `Key` de la fenêtre clé est distribué en premier. Sa valeur logique suit
les modificateurs réels (q/Q pour un Cmd-Q simple) ; la détection traduit séparément
avec Command seul et ignore les modificateurs supplémentaires uniquement pour ce
contrôle. La détection n’utilise jamais de keycode physique, et les keyDown de Command
ignorent l’interprétation du texte.

## Géométrie des écrans

`ApplicationHost.displays()` renvoie la topologie actuelle des écrans. Un `Monitor`
peut exposer ses bornes complètes dans le même espace global de points logiques,
relatif à l’écran principal avec origine en haut à gauche, que consomme
`WindowChrome.setPosition` : le coin supérieur gauche de l’écran principal sert
d’origine, les autres écrans conservent des coordonnées positives ou négatives et
les facteurs d’échelle de backing ne remettent pas cet espace à l’échelle.
`Monitor.bounds` vaut `null` lorsque le backend ne peut pas fournir honnêtement cet
espace — il ne faut jamais substituer une origine `(0, 0)` fabriquée — et ses
dimensions sont les dimensions logiques exactes de l’échantillon natif, et non une
valeur redérivée du `sizePx` arrondi, ce qui ferait perdre des points fractionnaires
avec des échelles non entières. `Monitor.boundsPx` expose le même échantillon en pixels
physiques : il dérive des bornes logiques exactes uniquement lorsque tous les écrans
partagent une même échelle, en arrondissant l’origine comme la taille physique, et reste
`null` dans les topologies à échelles mixtes plutôt que de fabriquer une origine
physique. L’exemple place la fenêtre de débogage à 24/32
points à l’intérieur du premier écran secondaire qui rapporte des bornes :

```kotlin
        // Display geometry: Monitor.bounds is the full display bounds in the same global,
        // primary-relative, top-left logical point space that WindowChrome.setPosition
        // consumes, so a debug window can be placed inside a secondary display. bounds is
        // null when the backend cannot honestly provide that space; never substitute a
        // fabricated (0, 0) origin.
        val topology = host.displays()
        if (topology != null) {
            val secondaryBounds = topology.monitors()
                .firstOrNull { it !== topology.primary }
                ?.bounds
            if (secondaryBounds != null) {
                val target = LogicalPosition(
                    secondaryBounds.origin.x + 24.0,
                    secondaryBounds.origin.y + 32.0,
                )
                createdDebug.chrome?.setPosition(target)
            }
        }
```

Les bornes sont un instantané pris au moment de la requête, et non une topologie
diffusée en continu : il n’existe aucune notification de connexion à chaud, et les
bornes `frame` complètes ne correspondent pas à `visibleFrame` (la barre de menus,
le Dock et le comportement de la zone utilisable restent hors de ce contrat).

État de la validation : les conversions et le placement sur le second écran ci-dessus
sont prouvés par des tests déterministes avec sources factices (dispositions à
droite/au-dessus/à gauche, origines négatives, tailles fractionnaires, échelles
mixtes et aller-retour indépendant sur trame brute). Ils ne remplacent pas un essai
réel avec deux écrans/Retina, qui reste un suivi manuel.

## Touches logiques et raccourcis

`WindowEvent.Key.physical` est indépendant de la disposition. `WindowEvent.Key.logical`
est traduit depuis la disposition Unicode active via `UCKeyTranslate` de kffi ; les
jeux peuvent donc utiliser les positions physiques pour les commandes indépendantes
de la disposition et les valeurs logiques pour les raccourcis qui en dépendent. Le
mappeur échantillonne paresseusement la source actuelle au plus une fois par tour de
boucle et met en cache les traductions par keycode, modificateurs Carbon et type de
clavier ; le cache est invalidé lorsque la source change.

`logical` vaut `null` lorsqu’aucune traduction n’a été tentée parce qu’aucune
disposition Unicode n’est disponible ou qu’un relâchement n’a aucun appui mémorisé.
Les touches de modification ne consultent jamais la disposition et rapportent `null` ;
Fn n’est pas distribué. `Key.Unidentified` signifie qu’une disposition a été consultée
mais que son résultat ne peut pas être représenté. `Key.Dead` signale une touche morte
armée, avec son accent isolé lorsqu’il est disponible. Un relâchement réutilise la
valeur logique mémorisée pour son appui. La composition des touches mortes reste gérée
par AppKit et le mappeur ne conserve aucun état de touche morte.

## Requêtes depuis un thread secondaire

`Window.requestRedraw` et `Window.requestClose` doivent s’exécuter sur le thread de
la boucle : sous AppKit, un appel hors de ce thread sur une fenêtre ouverte lève
`IllegalStateException`. Un thread secondaire — chargeur d’assets, callback réseau —
positionne donc un indicateur et appelle `EventLoop.wakeUp()`, qui est sûr depuis
n’importe quel thread ; la requête elle-même est ensuite émise sur le thread de la
boucle depuis `onAboutToWait` ou `onWindowEvent`, pour la fenêtre concernée —
l’exemple demande un redessin pour chaque fenêtre ouverte :

```kotlin
        // Secondary-thread request pattern: off-thread requestRedraw and
        // requestClose calls throw, so a worker thread (an asset loader, a
        // network callback) flips a flag and calls EventLoop.wakeUp(), which is
        // safe from any thread. onAboutToWait issues the request on the loop
        // thread, for every open window.
        val worker = Thread {
            workerWantsRedraw = true
            loop.wakeUp()
        }
        worker.isDaemon = true
        worker.start()
```

```kotlin
    private fun onKeyEvent(window: WindowId, event: WindowEvent.Key) {
        // Physical identity is layout-independent; the logical key is translated
        // from the active Unicode layout (null when no layout is available,
        // Key.Unidentified when its result is unrepresentable, Key.Dead for an
        // armed dead key), so games map physical positions for layout-independent
        // controls. Shortcuts are routed by the WindowId of the event: each key
        // acts on the window that received it, not on a fixed window.
        if (event.state != ButtonState.PRESSED || event.repeat) return
        when (event.physical) {
            PhysicalKey.Named(Scancode.F) -> toggleFullscreen(window)
            PhysicalKey.Named(Scancode.ESCAPE) -> {
                // Programmatic close: requestClose() asks the platform to
                // deliver CloseRequested, and the window is not closed until
                // close(). Issued here on the loop thread, for the window that
                // received the key.
                requestCloseWindow(window)
            }
            else -> Unit
        }
    }

    private fun requestCloseWindow(window: WindowId) {
        windows[window]?.requestClose()
    }
```

```kotlin
    override fun onAboutToWait(host: ApplicationHost) {
        // The secondary-thread request, issued here on the loop thread for
        // every open window.
        if (workerWantsRedraw) {
            workerWantsRedraw = false
            requestRedrawAll()
        }
```

## Focus et activation

Le focus est distribué par fenêtre sous forme de `WindowEvent.Focused` et piloté par
le natif : il n’existe aucune API de focus programmatique, et `activateOnShow`
contrôle uniquement si l’affichage d’une fenêtre en fait aussi la fenêtre clé. La
perte de focus de la fenêtre propriétaire du verrou (la fenêtre de jeu ici) libère
le verrouillage du pointeur à l’échelle du processus, et le retour du focus ne le
réactive pas automatiquement :

```kotlin
    private fun onFocusChanged(window: WindowId, focused: Boolean) {
        // Focus is per window and native-driven: there is no programmatic focus
        // API, and activateOnShow only controls whether showing makes the window
        // key. The pointer lock is process-wide with one owner (the game window
        // here): focus loss of the owner releases it, and focus return does not
        // relock automatically.
        if (!focused && window == gameId) {
            pointerLocked = false
        }
    }
```

## Verrouillage du pointeur et mouvements bruts

`Window.pointerLock` est nullable : `null` lorsque la plateforme ne peut pas
verrouiller le pointeur. AppKit n’autorise qu’un seul propriétaire à l’échelle du
processus, et le `setLocked(true)` d’une seconde fenêtre est refusé lorsque la
première détient le verrou. Les deltas bruts arrivent via `onDeviceEvent` sous forme
de `DeviceEvent.RawPointerMotion`, sans `WindowId` : chaque valeur distribuée
additionne les événements natifs depuis le précédent vidage, et l’exemple les
intègre dans un décalage de caméra unique à l’échelle du processus, partagé par le
rendu de chaque fenêtre. Un refus d’Input Monitoring sous macOS est rapporté comme
un échec typé `RequestError.Platform`, et non comme une exception :

```kotlin
        // Pointer lock is an optional capability: null when the platform has
        // none. It is process-wide state with one owner — the game window
        // here. Input Monitoring denial arrives as a typed
        // RequestError.Platform failure, not an exception.
        val lockResult = createdGame.pointerLock?.setLocked(true)
        pointerLocked = lockResult is RequestResult.Success
        if (lockResult is RequestResult.Failure && lockResult.error is RequestError.Platform) {
            println("pointer lock denied: ${lockResult.error.message}")
        }
```

```kotlin
    override fun onDeviceEvent(event: DeviceEvent) {
        when (event) {
            is DeviceEvent.RawPointerMotion -> {
                // Raw deltas arrive here, not under a WindowId: the lock has one
                // process-wide owner, so the deltas are integrated into one
                // process-wide camera offset, not into per-window state. Each
                // value sums the native events since the previous drain.
                if (pointerLocked) {
                    cameraX += event.dx
                    cameraY += event.dy
                }
            }
            else -> Unit
        }
    }
```

## Manettes de jeu

Les manettes de jeu sont disponibles uniquement sur macOS 13 et versions ultérieures.
`Capability.GAMEPAD` et un `ApplicationHost.gamepads()` non nul dépendent de cette
condition ; les systèmes antérieurs à macOS 13 reçoivent `false`/`null` et aucune
fabrique GameController native n’est ouverte. Aucun repli silencieux n’existe avant
macOS 13.

Une manette connectée émet `DeviceEvent.GamepadConnected`, puis un instantané initial
complet des boutons et axes — valeurs neutres comprises — pendant les premiers tours
de boucle. Il s’agit de notifications d’instantané, et non de transitions physiques
pendant le lancement : une manette standard entièrement mappée rapporte 17 boutons
et 6 axes, et `gamepads()` liste déjà son `GamepadInfo` (avec les nombres de boutons
et d’axes reconnus) pendant `onStart`. Les commandes standard sont mappées à partir
des noms réels des éléments GameController : A/B/X/Y deviennent
SOUTH/EAST/WEST/NORTH, les boutons d’épaule deviennent des bumpers, les clics des
sticks deviennent LEFT/RIGHT_STICK, les gâchettes produisent à la fois un bouton
numérique et un axe analogique (limités à `0.0..1.0`), Menu/Options/Home deviennent
START/SELECT/HOME, le dpad devient quatre boutons numériques (up=+Y, down=-Y,
left=-X, right=+X, avec un seuil d’appui de 0.5), et les sticks deviennent quatre
axes avec Y positif vers le haut, limités à `-1.0..1.0`. Les entrées inconnues,
ambiguës, à alias modifié, au type incompatible ou non finies sont ignorées sans
modifier les nombres reconnus.

Les identifiants portables `GamepadId` sont alloués par le backend, jamais dérivés de
l’identité native : une reconnexion reçoit un nouvel identifiant et un nouvel
instantané, une déconnexion émet exactement un `GamepadDisconnected`, supprime les
informations et abandonne les entrées tardives. Les callbacks natifs se contentent
d’ajouter des événements détachés à une FIFO protégée par verrou et de réveiller la
boucle (ainsi, `ControlFlow.Wait` et `WaitUntil` se réveillent tous deux) ; la
distribution a lieu sur le thread de la boucle après les événements du pointeur, en
préservant la FIFO par source et les paires appui/relâchement des boutons, avec
suppression des échantillons en double. Lors de la fermeture finale, les observations
de manette puis la fermeture de session ont lieu avant la fermeture des fenêtres,
afin qu’aucune tempête de déconnexions synthétiques ne se produise et qu’aucun
callback n’arrive après `onExit`.

La vibration est volontairement non implémentée : `GamepadSource.setRumble` renvoie
`RequestError.Unsupported` tant que la source est active et `RequestError.Invalid`
après sa fermeture, sans aucun appel à l’haptique. La validation sur matériel réel
nécessite une activation manuelle explicite (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`, voir
Vérification) ; les tests avec natif factice ne prouvent pas le comportement
matériel, et les conventions de signe du stick/dpad suivent les axes documentés de
GameController, positifs vers le haut et vers la droite.

## Plein écran

Le raccourci F est routé par le `WindowId` de l’événement clavier — il bascule la
fenêtre qui a reçu la touche — et l’état de plein écran est suivi par fenêtre.
`toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)` est vrai uniquement sur macOS 26
et versions ultérieures ; `FullscreenMode.Exclusive` y est honoré et rapporte
`RequestError.Unsupported` sur les systèmes antérieurs. `FullscreenMode.Borderless`
est disponible pour toute fenêtre, mais exige `resizable = true` et
`visible = true`. Quittez avec `setFullscreen(null)` avant de changer de mode : une
bascule directe Borderless <-> Exclusive est refusée avec `RequestError.Invalid` :

```kotlin
    private fun toggleFullscreen(window: WindowId) {
        val chrome = windows[window]?.chrome ?: return
        // Exclusive fullscreen is honoured on macOS 26+ only, when the toolkit
        // reports the capability; Borderless is available wherever a window is.
        if (toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)) {
            println("exclusive fullscreen is available on this system")
        }
        // Per-window fullscreen state: exit with setFullscreen(null) before
        // switching modes; a direct Borderless <-> Exclusive switch is refused
        // with RequestError.Invalid.
        val request = if (window in fullscreenWindows) null else FullscreenMode.Borderless
        val result = chrome.setFullscreen(request)
        if (result is RequestResult.Success) {
            if (request == null) {
                fullscreenWindows.remove(window)
            } else {
                fullscreenWindows.add(window)
            }
        }
    }
```

## Cadence des images et redessin

`ControlFlow.WaitUntil` est une échéance absolue dans l’échelle de
`ApplicationHost.now()`, et non une durée relative à celle-ci ; une échéance située à
`now()` ou avant produit un tour de rattrapage non bloquant. Dérivez chaque cible
d’une origine unique — la formule `origin + frameIndex * frameBudget` — plutôt que
de `now() + budget` à chaque image, afin que les images en retard n’accumulent pas
de dérive. kadre gère uniquement l’attente et la distribution des événements ; vsync,
la présentation et l’acquisition du drawable restent à la charge du moteur de rendu.
`WindowEvent.RedrawRequested` provient uniquement de `Window.requestRedraw()` et est
fusionné en au plus un événement par fenêtre et par tour ; l’exemple pilote l’image
suivante de chaque fenêtre ouverte depuis `onAboutToWait`, et chaque fenêtre effectue
son rendu à partir de son propre état lorsqu’un `RedrawRequested` arrive. Pendant une
suspension, n’effectuez aucun rendu depuis le `onAboutToWait` qui suit `onSuspended`,
ni depuis les tours suivants, jusqu’à l’arrivée de `onResumed` :

```kotlin
        if (!suspended) {
            // Drive the next frame of every open window: RedrawRequested
            // originates only from Window.requestRedraw() and is coalesced per
            // window per turn. Each window then renders from its own
            // per-window state when its RedrawRequested arrives.
            requestRedrawAll()
        }

        // Frame pacing (application-wide): WaitUntil is an absolute deadline in
        // the ApplicationHost.now() scale, not a relative duration. Derive every
        // target from one origin so late frames do not accumulate drift.
        frameIndex += 1
        host.controlFlow = ControlFlow.WaitUntil(frameOrigin + frameBudget * frameIndex)
    }

    // Ask a redraw for every open window; each request is coalesced per window
    // and per turn.
    private fun requestRedrawAll() {
        for (window in windows.values) {
            window.requestRedraw()
        }
    }
```

```kotlin
    private fun render(window: WindowId) {
        // No rendering while suspended: not from the onAboutToWait that follows
        // onSuspended, nor from later turns, until onResumed arrives.
        if (suspended) return
        // Per-window renderer state: this window renders with its own layer and
        // its own drawable size, read under its own WindowId.
        val layer = metalLayers[window] ?: return
        val size = drawableSizes[window] ?: return
        drawFrame(window, layer, size)
    }
```

La fonction `drawFrame` de l’extrait se contente d’afficher les entrées propres à
chaque fenêtre. Aucun scénario de ce dépôt n’acquiert de drawable Metal, ne dessine
ni ne présente d’image. L’attente du backend et la distribution des redessins sont
couvertes par les scénarios cités, mais l’acquisition du drawable, la présentation,
vsync/le cadencement des images et la gestion de la perte de périphérique restent
sous la responsabilité du moteur de rendu et doivent être validés par le
consommateur ; ce guide ne revendique aucune validation Metal de bout en bout.

## Suspension et reprise

`Application.onSuspended` et `Application.onResumed` sont distribués sur le thread
principal, dans l’ordre FIFO et sans doublon ; l’état suspendu est
`hidden || occluded`. Lors d’une suspension, l’indicateur global à l’application
arrête le rendu de chaque fenêtre et le consommateur met en pause son propre travail
de rendu ; la couche native et la taille du drawable restent valides entre suspension
et reprise sous AppKit ; elles sont donc conservées — les ressources de la swapchain
sont libérées sur `SurfaceEvent.Lost` et lors de la fermeture finale (`onExit`), pas
lors d’une suspension :

```kotlin
    override fun onSuspended(host: ApplicationHost) {
        // Pause rendering: no rendering from the onAboutToWait that follows
        // this call, nor from later turns, until onResumed. The flag is
        // application-wide, so it gates every window's render, and the consumer
        // pauses its own rendering work. The native layer and drawable size
        // stay valid across suspend/resume on AppKit, so the per-window maps
        // are kept; swapchain resources are released on SurfaceEvent.Lost and
        // on final teardown (onExit), not on suspend.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        // Rendering may resume: nothing was released on suspend — the
        // per-window layer and size stayed valid — so only the application-wide
        // flag is cleared and every window renders again from its own state.
        suspended = false
    }
```

## Garanties de distribution et chemins d’échec

Les garanties portables restent celles documentées sur les callbacks `Application`.
Les précisions suivantes sont propres à AppKit ; ce sont celles écrites dans le KDoc
de `Application.onSuspended`, `Application.onResumed`, `Application.onExit`,
`WindowEvent.RedrawRequested` et `EventLoop.wakeUp` :

- Une transition de suspension dont la notification native entre en concurrence avec
  la fermeture de la boucle peut être perdue : l’état suspendu n’est pas garanti
  d’être observé lorsque la boucle est déjà en cours de sortie.
- Les transitions de suspension/reprise en attente sont distribuées dans l’ordre
  FIFO avant `onExit`, sauf si la distribution elle-même échoue ou si la boucle
  n’a jamais démarré : aucune transition n’est distribuée avant un démarrage échoué,
  et les transitions encore en file après le vidage final sont ignorées.
- Les callbacks finaux de fenêtre et de surface sont distribués avant `onExit` sur
  chaque chemin de nettoyage où la distribution elle-même ne lève pas d’exception ;
  une distribution qui lève une exception abandonne les événements restants, et tout
  élément encore en file après le vidage final est abandonné plutôt que distribué
  tardivement.
- Une demande de redessin en attente sur une fenêtre fermée avant le tour suivant
  est ignorée.
- Un réveil qui arrive après la fermeture de la boucle ou le début de sa sortie ne
  distribue rien.

## Limites actuelles

Le backend AppKit actuel ne permet pas d’exprimer les éléments suivants. Il s’agit
de limites du backend, documentées plutôt que masquées :

1. Aucune API de focus programmatique sur `WindowChrome`.
2. Aucun mouvement brut du pointeur par fenêtre : `DeviceEvent.RawPointerMotion`
   ne porte aucun `WindowId`, car le verrou n’a qu’un seul propriétaire à l’échelle
   du processus.
3. L’adoption d’une surface externe (`ApplicationHost.createWindow` avec une cible
   `ExternalSurface`) rapporte toujours `RequestError.Unsupported`.
4. La saisie de texte repose uniquement sur des validations : `WindowEvent.Text` ne
   transporte les validations immédiates de chaînes natives que depuis le callback
   `NSTextInputClient` nommé `insertText:` dans la vue ayant le focus (NSString et
   NSAttributedString, copiés immédiatement, plages UTF-16 comprises), jamais depuis
   les chaînes brutes de répondeur `NSEvent`, ainsi qu’au plus un `Text` de nouvelle
   ligne différé par chaîne d’interprétation la plus externe après une terminaison
   normale lorsque Return est interprété uniquement comme `insertNewline:` sans
   validation `insertText:` nulle part dans cette chaîne. Les frames internes
   n’émettent jamais ce repli. Le texte marqué (IME) est suivi par fenêtre mais
   jamais émis ; un keyDown éligible sans Command est interprété exactement une fois
   après son événement `Key`, et une perte de focus ou une fermeture annule la
   composition sans validation obsolète ni rejeu. L’affichage en ligne du texte
   marqué, la géométrie des candidats par caractère et la validation réelle des
   touches mortes et d’IME avec de vraies sources de saisie restent manuels ou hors
   périmètre ; ils ne sont pas revendiqués sur la base d’événements synthétiques. La
   traduction des touches logiques est décrite ci-dessus ; elle ne fournit ni
   l’affichage du texte marqué ni des événements de composition IME.
5. Le repositionnement du curseur (`CursorControl.setPosition`) rapporte
   `RequestError.Unsupported`.
6. Aucun redessin piloté par un display link ou vsync :
   `WindowEvent.RedrawRequested` provient uniquement de `Window.requestRedraw()`.
7. La géométrie des écrans est échantillonnée, non diffusée en continu :
   `Monitor.bounds` reflète la dernière requête, il n’existe aucune notification de
   connexion à chaud, et le placement multi-écrans est validé uniquement avec des
   sources factices, pas sur du matériel réel à deux écrans ou Retina.
8. La vibration des manettes (`GamepadSource.setRumble`) rapporte
   `RequestError.Unsupported` tant que la source est active et `RequestError.Invalid`
   après sa fermeture ; aucun appel haptique n’est effectué. La prise en charge des
   manettes elle-même exige macOS 13+, et la validation sur matériel réel nécessite
   une activation manuelle explicite (`KADRE_APPKIT_GAMEPAD_HARDWARE=1`), non
   revendiquée à partir des tests avec natif factice.
9. Un `WindowAttributes.appId` non vide rapporte `RequestError.Unsupported` à la
   création, avant toute création de ressource native : AppKit n’a aucune identité
   d’application à définir sur un `NSWindow`. La valeur vide par défaut est acceptée,
   et `activateOnShow` reste honoré comme décrit ci-dessus.

## Vérification

Uniquement de vraies tâches Gradle ; le nom de la tâche de documentation a été
confirmé avec `./gradlew :docs:tasks --all` :

```bash
# AppKit verification entry point: forks the conformance driver and the native
# scenarios on the process main thread with -XstartOnFirstThread.
./gradlew :kadre-appkit:test

# Fast lane for every module, including :kadre-appkit:test.
./gradlew jvmCheck

# Full verification, including the ABI validation.
./gradlew check

# The published ABI dumps must stay unchanged by documentation work.
./gradlew :kadre:checkKotlinAbi :kadre-appkit:checkKotlinAbi

# The docs pipeline: Dokka output embedded into the MkDocs site.
./gradlew :docs:embedDokkaIntoMkDocs
```

La validation comportementale repose toujours sur les scénarios natifs existants,
cités par leur nom : `multi-window`, `waituntil-deadline-wake`,
`programmatic-request-thread` et `surface-loss`, ainsi que les pilotes de
suspension/reprise et de verrouillage du pointeur. Ils s’exécutent dans
`:kadre-appkit:test` sur un hôte macOS.

Le comportement des touches logiques est couvert par `AppKitLogicalKeyMappingTest` et
`AppKitLogicalKeyLayoutsTest` avec des dispositions factices, ainsi que par
`AppKitLogicalKeyLoopScenarioTest`, qui exécute la vraie boucle avec des dispositions
factices et ne sélectionne ou ne modifie jamais une véritable source de saisie.
`AppKitWindowInputTest` couvre le routage de Cmd-Q et les cas de modificateurs. Le
scénario natif `multi-window` vérifie également la distribution de la terminaison,
la distribution de Cmd-Q avec un keycode calculé en lecture seule depuis la
disposition actuelle (`computeCommandQKeyCode`), et le routage de `performClose` par
fenêtre.

`AppKitTextInputScenarioTest` couvre les callbacks `NSTextInputClient` synthétiques,
l’annulation sur perte de focus/fermeture et le comportement des nouvelles lignes
différées. Son marqueur `MANUAL-OPT-IN` est explicite : les touches mortes avec de
vraies sources de saisie et la sélection de candidats IME ne sont pas validées par
ce scénario.

Le comportement des manettes est validé par les tests unitaires avec natif factice et
par les scénarios `AppKitGamepadLoopProcessTest` lancés dans des processus fils
(`wiring`, `gate-pre13`, `wait-wake`, `waituntil-wake`) ; la validation sur matériel
réel est l’activation manuelle explicite `AppKitGamepadHardwareScenarioTest`
(`KADRE_APPKIT_GAMEPAD_HARDWARE=1`), qui affiche ce que le backend observe afin qu’un
humain le compare aux appuis physiques et ne revendique jamais une preuve obtenue
avec des éléments factices.

L’acquisition du drawable Metal, le dessin, la présentation, vsync et la perte de
périphérique ne sont pas couverts par ces tests ; l’extrait du guide se contente
d’afficher les entrées des images. La validation réelle de Metal et des entrées
matérielles reste un suivi distinct, à la charge du consommateur ou manuel.

## L’extrait de code complet

Le fichier compilé complet, dont chaque bloc `kotlin` ci-dessus est un extrait :

```kotlin
/*
AppKit consumer guide snippet.

Single source of truth for the `kotlin` code blocks of docs/docs/appkit-guide.md
and docs/docs/appkit-guide.fr.md: every block in those pages is a verbatim
excerpt of this file, and one block is the whole file. This file compiles
against the real public API with warnings as errors. It is documentation, not a
test: no Gradle task, scenario or driver runs it.

Consumer build setup (Kotlin DSL), quoted verbatim by the guide:

repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/") {
        mavenContent { snapshotsOnly() }
    }
}

dependencies {
    implementation("org.graphiks:kadre-appkit:1.0.0-SNAPSHOT")
}

The snapshots repository is snapshots-only and is required because the kffi
1.0.0-SNAPSHOT runtime dependencies (org.graphiks.kffi:objc and
org.graphiks.kffi:posix) resolve there; a release line needs a released kffi
first. Start the JVM with -XstartOnFirstThread (AppKit gates window creation on
the process main thread) and --enable-native-access=ALL-UNNAMED (the kffi
bindings go through the FFM API).
*/
package org.graphiks.kadre.appkit.guide

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kadre.Application
import org.graphiks.kadre.ApplicationHost
import org.graphiks.kadre.ButtonState
import org.graphiks.kadre.Capability
import org.graphiks.kadre.ControlFlow
import org.graphiks.kadre.DeviceEvent
import org.graphiks.kadre.EventLoop
import org.graphiks.kadre.EventLoopConfig
import org.graphiks.kadre.FullscreenMode
import org.graphiks.kadre.LogicalPosition
import org.graphiks.kadre.LogicalSize
import org.graphiks.kadre.NativeSurface
import org.graphiks.kadre.PhysicalKey
import org.graphiks.kadre.PhysicalSize
import org.graphiks.kadre.RequestError
import org.graphiks.kadre.RequestResult
import org.graphiks.kadre.Scancode
import org.graphiks.kadre.SurfaceEvent
import org.graphiks.kadre.Toolkit
import org.graphiks.kadre.Window
import org.graphiks.kadre.WindowAttributes
import org.graphiks.kadre.WindowEvent
import org.graphiks.kadre.WindowId
import org.graphiks.kadre.appkit.AppKitToolkit

/**
 * Entry point of the guide example. `runBlocking` must run on the process main
 * thread, which is why the JVM starts with `-XstartOnFirstThread`. At most one
 * AppKit event loop may be active per process: nested or concurrent
 * `runBlocking` calls are refused. `runBlocking` releases the active-loop guard
 * when it returns, so a sequential run with a NEW loop may follow; the `finally`
 * here only closes this loop, and a closed loop cannot run again.
 */
fun main() {
    val toolkit = AppKitToolkit()
    val loop = toolkit.createEventLoop(EventLoopConfig())
    try {
        loop.runBlocking(GuideApplication(toolkit, loop))
    } finally {
        loop.close()
    }
}

/**
 * The guide's complete example: a game window that activates on show and a
 * debug window shown without activation. Every event is routed by its
 * [WindowId], and every per-window piece of state — registry entry, renderer
 * layer, drawable size, fullscreen flag — is keyed by that id, so one window's
 * events never touch another window's state. Also demonstrates pointer lock,
 * frame pacing and the secondary-thread request pattern.
 */
private class GuideApplication(
    private val toolkit: Toolkit,
    private val loop: EventLoop,
) : Application {

    // Per-window state, keyed by WindowId: each open window keeps its own
    // registry entry, renderer layer, drawable size and fullscreen flag, so a
    // Created, Resized, Lost, key or close event only ever touches the entry
    // of the window it belongs to.
    private val windows = mutableMapOf<WindowId, Window>()
    private val metalLayers = mutableMapOf<WindowId, NativeSurface.MetalLayer>()
    private val drawableSizes = mutableMapOf<WindowId, PhysicalSize>()
    private val fullscreenWindows = mutableSetOf<WindowId>()

    // Role marker: which id is the game window (the pointer-lock owner and the
    // window whose close exits the application).
    private var gameId: WindowId? = null

    // Application-wide state: one suspend flag and one pacing origin/index
    // shared by every window of the application.
    private var suspended = false
    private var frameOrigin: Duration = Duration.ZERO
    private var frameIndex = 0
    private val frameBudget = 16.milliseconds

    // Process-wide state: the pointer lock has one owner per process (the game
    // window here), and the raw motion stream carries no WindowId, so its
    // deltas are integrated into one camera offset shared by every render.
    private var pointerLocked = false
    private var cameraX = 0.0
    private var cameraY = 0.0

    // Secondary-thread request pattern: the worker only flips this flag and
    // wakes the loop; the request itself is issued on the loop thread.
    @Volatile private var workerWantsRedraw = false

    override fun onStart(host: ApplicationHost) {
        frameOrigin = host.now()

        // The game window activates on show; the debug window is shown without
        // being made key. Both are resizable and visible, which Borderless
        // fullscreen requires.
        val gameResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide game",
                size = LogicalSize(640.0, 480.0),
                visible = true,
                resizable = true,
                activateOnShow = true,
            ),
        )
        val createdGame = gameResult.getOrNull()
        if (createdGame == null) {
            host.exit()
            return
        }
        gameId = createdGame.id
        windows[createdGame.id] = createdGame

        val debugResult = host.createWindow(
            WindowAttributes(
                title = "kadre guide debug",
                size = LogicalSize(320.0, 240.0),
                visible = true,
                resizable = true,
                activateOnShow = false,
            ),
        )
        val createdDebug = debugResult.getOrNull()
        if (createdDebug == null) {
            host.exit()
            return
        }
        windows[createdDebug.id] = createdDebug

        // Display geometry: Monitor.bounds is the full display bounds in the same global,
        // primary-relative, top-left logical point space that WindowChrome.setPosition
        // consumes, so a debug window can be placed inside a secondary display. bounds is
        // null when the backend cannot honestly provide that space; never substitute a
        // fabricated (0, 0) origin.
        val topology = host.displays()
        if (topology != null) {
            val secondaryBounds = topology.monitors()
                .firstOrNull { it !== topology.primary }
                ?.bounds
            if (secondaryBounds != null) {
                val target = LogicalPosition(
                    secondaryBounds.origin.x + 24.0,
                    secondaryBounds.origin.y + 32.0,
                )
                createdDebug.chrome?.setPosition(target)
            }
        }

        // Pointer lock is an optional capability: null when the platform has
        // none. It is process-wide state with one owner — the game window
        // here. Input Monitoring denial arrives as a typed
        // RequestError.Platform failure, not an exception.
        val lockResult = createdGame.pointerLock?.setLocked(true)
        pointerLocked = lockResult is RequestResult.Success
        if (lockResult is RequestResult.Failure && lockResult.error is RequestError.Platform) {
            println("pointer lock denied: ${lockResult.error.message}")
        }

        // Secondary-thread request pattern: off-thread requestRedraw and
        // requestClose calls throw, so a worker thread (an asset loader, a
        // network callback) flips a flag and calls EventLoop.wakeUp(), which is
        // safe from any thread. onAboutToWait issues the request on the loop
        // thread, for every open window.
        val worker = Thread {
            workerWantsRedraw = true
            loop.wakeUp()
        }
        worker.isDaemon = true
        worker.start()
    }

    override fun onWindowEvent(window: WindowId, event: WindowEvent) {
        // Every event arrives under its own WindowId: route per window, never
        // per application, and keep each window's state under its own id.
        when (event) {
            is WindowEvent.Surface -> onSurfaceEvent(window, event.event)
            WindowEvent.RedrawRequested -> render(window)
            WindowEvent.CloseRequested -> closeWindow(window)
            is WindowEvent.Focused -> onFocusChanged(window, event.focused)
            is WindowEvent.Key -> onKeyEvent(window, event)
            else -> Unit
        }
    }

    private fun onSurfaceEvent(window: WindowId, event: SurfaceEvent) {
        // Per-window renderer state: each event updates only the entry of the
        // window it arrives under.
        when (event) {
            is SurfaceEvent.Created -> {
                // Renderer responsibility: build the swapchain of THIS window
                // from its native handle and its drawable size.
                val surface = event.surface
                if (surface is NativeSurface.MetalLayer) {
                    metalLayers[window] = surface
                }
                drawableSizes[window] = event.sizePx
            }
            is SurfaceEvent.Resized -> {
                // Renderer responsibility: resize the swapchain of THIS window
                // to its new drawable size. AppKit keeps the same CAMetalLayer
                // across resizes, so the handle is not replaced.
                drawableSizes[window] = event.sizePx
            }
            SurfaceEvent.Lost -> {
                // Renderer responsibility: release the swapchain of THIS window
                // only. From this callback on, that window's surface.current
                // reads null and the loss is terminal for it; the other window
                // keeps its own state and keeps rendering.
                metalLayers.remove(window)
                drawableSizes.remove(window)
                fullscreenWindows.remove(window)
            }
        }
    }

    private fun onFocusChanged(window: WindowId, focused: Boolean) {
        // Focus is per window and native-driven: there is no programmatic focus
        // API, and activateOnShow only controls whether showing makes the window
        // key. The pointer lock is process-wide with one owner (the game window
        // here): focus loss of the owner releases it, and focus return does not
        // relock automatically.
        if (!focused && window == gameId) {
            pointerLocked = false
        }
    }

    private fun onKeyEvent(window: WindowId, event: WindowEvent.Key) {
        // Physical identity is layout-independent; the logical key is translated
        // from the active Unicode layout (null when no layout is available,
        // Key.Unidentified when its result is unrepresentable, Key.Dead for an
        // armed dead key), so games map physical positions for layout-independent
        // controls. Shortcuts are routed by the WindowId of the event: each key
        // acts on the window that received it, not on a fixed window.
        if (event.state != ButtonState.PRESSED || event.repeat) return
        when (event.physical) {
            PhysicalKey.Named(Scancode.F) -> toggleFullscreen(window)
            PhysicalKey.Named(Scancode.ESCAPE) -> {
                // Programmatic close: requestClose() asks the platform to
                // deliver CloseRequested, and the window is not closed until
                // close(). Issued here on the loop thread, for the window that
                // received the key.
                requestCloseWindow(window)
            }
            else -> Unit
        }
    }

    private fun requestCloseWindow(window: WindowId) {
        windows[window]?.requestClose()
    }

    private fun closeWindow(window: WindowId) {
        // CloseRequested asks; the window is not closed until close(), which is
        // idempotent and must run on the loop thread. The window leaves the
        // registry here; its per-window renderer state is dropped when its
        // SurfaceEvent.Lost arrives.
        windows.remove(window)?.close()
    }

    private fun toggleFullscreen(window: WindowId) {
        val chrome = windows[window]?.chrome ?: return
        // Exclusive fullscreen is honoured on macOS 26+ only, when the toolkit
        // reports the capability; Borderless is available wherever a window is.
        if (toolkit.supports(Capability.EXCLUSIVE_FULLSCREEN)) {
            println("exclusive fullscreen is available on this system")
        }
        // Per-window fullscreen state: exit with setFullscreen(null) before
        // switching modes; a direct Borderless <-> Exclusive switch is refused
        // with RequestError.Invalid.
        val request = if (window in fullscreenWindows) null else FullscreenMode.Borderless
        val result = chrome.setFullscreen(request)
        if (result is RequestResult.Success) {
            if (request == null) {
                fullscreenWindows.remove(window)
            } else {
                fullscreenWindows.add(window)
            }
        }
    }

    override fun onDeviceEvent(event: DeviceEvent) {
        when (event) {
            is DeviceEvent.RawPointerMotion -> {
                // Raw deltas arrive here, not under a WindowId: the lock has one
                // process-wide owner, so the deltas are integrated into one
                // process-wide camera offset, not into per-window state. Each
                // value sums the native events since the previous drain.
                if (pointerLocked) {
                    cameraX += event.dx
                    cameraY += event.dy
                }
            }
            else -> Unit
        }
    }

    override fun onAboutToWait(host: ApplicationHost) {
        // The secondary-thread request, issued here on the loop thread for
        // every open window.
        if (workerWantsRedraw) {
            workerWantsRedraw = false
            requestRedrawAll()
        }

        // Exit once the game window is closed: host.window(id) returns null for
        // a closed window.
        val id = gameId
        if (id != null && host.window(id) == null) {
            host.exit()
            return
        }

        if (!suspended) {
            // Drive the next frame of every open window: RedrawRequested
            // originates only from Window.requestRedraw() and is coalesced per
            // window per turn. Each window then renders from its own
            // per-window state when its RedrawRequested arrives.
            requestRedrawAll()
        }

        // Frame pacing (application-wide): WaitUntil is an absolute deadline in
        // the ApplicationHost.now() scale, not a relative duration. Derive every
        // target from one origin so late frames do not accumulate drift.
        frameIndex += 1
        host.controlFlow = ControlFlow.WaitUntil(frameOrigin + frameBudget * frameIndex)
    }

    // Ask a redraw for every open window; each request is coalesced per window
    // and per turn.
    private fun requestRedrawAll() {
        for (window in windows.values) {
            window.requestRedraw()
        }
    }

    private fun render(window: WindowId) {
        // No rendering while suspended: not from the onAboutToWait that follows
        // onSuspended, nor from later turns, until onResumed arrives.
        if (suspended) return
        // Per-window renderer state: this window renders with its own layer and
        // its own drawable size, read under its own WindowId.
        val layer = metalLayers[window] ?: return
        val size = drawableSizes[window] ?: return
        drawFrame(window, layer, size)
    }

    private fun drawFrame(window: WindowId, layer: NativeSurface.MetalLayer, size: PhysicalSize) {
        // The consumer's renderer lives here. This snippet only prints the
        // per-window inputs; it does not acquire a drawable, draw or present.
        // A real renderer must acquire the drawable from `layer`, draw at `size`,
        // apply the process-wide camera offset (`cameraX`, `cameraY`) built from
        // raw motion, then present. kadre owns waiting and event delivery only;
        // vsync, presentation, drawable acquisition and device-loss handling stay
        // renderer-owned and remain consumer validation work.
        println(
            "frame window=${window.raw} layer=${layer.layer.raw}" +
                " size=${size.width}x${size.height} camera=$cameraX,$cameraY",
        )
    }

    override fun onSuspended(host: ApplicationHost) {
        // Pause rendering: no rendering from the onAboutToWait that follows
        // this call, nor from later turns, until onResumed. The flag is
        // application-wide, so it gates every window's render, and the consumer
        // pauses its own rendering work. The native layer and drawable size
        // stay valid across suspend/resume on AppKit, so the per-window maps
        // are kept; swapchain resources are released on SurfaceEvent.Lost and
        // on final teardown (onExit), not on suspend.
        suspended = true
    }

    override fun onResumed(host: ApplicationHost) {
        // Rendering may resume: nothing was released on suspend — the
        // per-window layer and size stayed valid — so only the application-wide
        // flag is cleared and every window renders again from its own state.
        suspended = false
    }

    override fun onExit(host: ApplicationHost) {
        // Last callback: the final window and surface callbacks were delivered
        // before this runs, and no callback is dispatched once runBlocking
        // returns. Every per-window map is cleared here.
        windows.clear()
        metalLayers.clear()
        drawableSizes.clear()
        fullscreenWindows.clear()
    }
}
```
