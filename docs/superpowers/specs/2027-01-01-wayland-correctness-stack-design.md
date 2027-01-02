# Stack de correction Wayland — design

- Date : 2027-01-01
- Base Kadre : `516149432fe69d02fefb9b5253cd5df5ac71c0a4` (`origin/master`)
- Base kffi : `eba4a0ed68d488793fdf56a7ef51e69ecc8e4954` (`origin/master`)
- Livraison : correctness-first, PR stackées en draft, revue utilisateur après la tranche, sans auto-merge

## 1. Objectif et périmètre

Fiabiliser la fermeture, le dispatch, le flush et la configuration du backend Wayland avant d’attaquer le backlog fonctionnel plus large. La tranche contient quatre PR Kadre et une PR kffi préalable avec refactor breaking direct. Chaque PR doit compiler et passer ses tests à son head, une fois les checkpoints de dépendances satisfaits.

Les frontières de production sont strictes : kffi possède l’API native de flush et la capture d’errno ; Kadre possède `DisplayPoller`, la machine à états et les fenêtres. Les raccourcis de test restent dans les sources de test et ne fuient pas dans le code de production. Aucun nouveau système de validation ABI n’est ajouté à kffi dans cette tranche : kffi n’en possède pas à sa base, tandis que Kadre conserve ses dumps et tâches `checkKotlinAbi`/`updateKotlinAbi`.

Hors périmètre explicite de cette tranche :

- clés logiques, texte, scale de surface, chrome runtime, pointer lock, curseur, gamepads et adoption de surfaces externes ;
- nouvelle garantie multi-loop ;
- nouveau contrat de callbacks portable commun à tous les backends ;
- promesse de rapporter toutes les erreurs de destruction tant que certains `close()` kffi managés les masquent ;
- implémentation de requêtes limitées par le protocole, comme `setPosition` ou `WindowLevel`, sans design protocole dédié.

Ces sujets restent dans le backlog Wayland ultérieur et auront chacun leur spec.

## 2. Décisions validées

1. `Window.close()` peut être appelé depuis n’importe quel thread. Il est asynchrone et documenté : fermeture logique et invalidation du handle immédiates, destruction des proxies lors d’un tour ultérieur de la loop.
2. `close()` reste idempotent. Les autres opérations natives de fenêtre sont réservées au thread propriétaire pour éviter toute course avec la destruction.
3. La première PR Kadre introduit une file de fermeture possédée par la loop. Tout `close()`, y compris sur le thread de loop, met la destruction en file ; aucun ne détruit inline dans l’appel public.
4. La deuxième PR Kadre couvre à la fois l’unwind exception-safe et le déplacement des mutations configure hors des upcalls natifs. Cet amendement est nécessaire car kffi isole les exceptions des listeners.
5. Une PR kffi remplace directement `flush(): Int` par des résultats typés avant la PR Kadre de backpressure. C’est un refactor breaking : aucune ancienne signature ni API additive transitoire n’est conservée, les 14 call sites de test kffi et tous les call sites Kadre sont migrés, `CHANGELOG.md` et le footer `BREAKING CHANGE` documentent le changement. kffi n’a pas de dumps ABI à sa base ; seuls les checks ABI existants de Kadre sont exécutés.
6. L’absence de mode de décoration initial ouvre le gate après 5 secondes avec mode inconnu et un avertissement unique. Aucun mode n’est synthétisé.
7. Pour `resizable=false`, le fixed-size gagne : après le premier configure, `min = max = taille configurée`. `minSize` n’est appliqué que si `resizable=true` ; le KDoc doit expliciter cette politique.
8. Les reliquats positifs de `WaitUntil` sont arrondis à au moins 1 ms, comme Win32. Les deadlines expirées restent non bloquantes et le cap `Int.MAX_VALUE` est conservé.

## 3. Stack et dépendances

| Ordre | Dépôt | PR | Base / checkpoint | Périmètre |
|---|---|---|---|---|
| 1 | Kadre | `fix(kadre): marshal Wayland window close onto event loop` | `master` | File de close asynchrone, fermeture logique, destruction sur la loop, sweep final du registry |
| 2 | Kadre | `fix(kadre): make Wayland dispatch and unwind exception-safe` | PR 1 | Payloads configure bruts, mutations natives après dispatch, cleanup du prepared read, teardown et propagation des exceptions |
| 3 | kffi | `feat(shared): return typed Wayland flush results` | `master` kffi | Remplacement breaking de `flush(): Int` par `Flushed`, `WouldBlock`, `Failed(errno)`, capture immédiate d’errno, migration des 14 call sites de test et `CHANGELOG.md` |
| 4 | Kadre | `fix(kadre): handle Wayland flush backpressure` | PR 2 + snapshot de la PR 3 kffi fusionnée et publiée | Migration de tous les call sites Kadre, `POLLOUT` conditionnel, flags de readiness indépendants et machine à états du flush |
| 5 | Kadre | `fix(kadre): harden Wayland configure and deadlines` | PR 4 | Clamp fixed-size au premier configure, timeout de décoration de 5 s et arrondi sub-milliseconde |

Noms de branches proposés :

- `fix/wayland-close-marshal`
- `fix/wayland-exception-safe-dispatch`
- `feat/wayland-flush-result` dans kffi
- `fix/wayland-flush-backpressure`
- `fix/wayland-configure-deadlines`

La dépendance cross-repo est un checkpoint de publication, pas une base Git. La PR Kadre de flush reste en draft jusqu’à la fusion de la PR kffi et la publication de son `1.0.0-SNAPSHOT`. Aucun composite build n’est introduit. Le refactor breaking direct implique une fenêtre acceptée où Kadre `master` ne compile plus entre le merge kffi et le merge de la PR Kadre de flush : ces deux PR seront mergées consécutivement après approbation de la tranche, sans publication de Kadre entre les deux. Les notes des deux PR documenteront ce `BREAKING CHANGE`. kffi publie des snapshots sur Maven Central : ne pas avoir trouvé d’autres call sites dans les sources Kadre/kffi ne prouve pas l’absence de consommateurs externes ; le risque de les casser est explicitement accepté.

## 4. Architecture

### 4.1 Close asynchrone

Ajouter une MPSC interne `WaylandCloseQueue`, possédée par la loop, et un cycle de vie atomique par `WaylandWindow` :

```text
OPEN -> CLOSE_QUEUED -> DESTROYING -> CLOSED
  tout thread       drain loop seulement       drain loop seulement
```

Invariants :

- Le premier compare-and-set depuis `OPEN` gagne et linéarise la fermeture logique. Les appels dupliqués retournent sans observer de handle vivant.
- `SurfaceHost.current` dépend du cycle de vie et retourne `null` sauf dans l’état `OPEN` ; effacer un champ handle séparé plus tard ne suffit pas.
- Exactement une commande de close est mise en file par fenêtre, puis `PosixWakeup.signal()` est appelé.
- Soumission, wakeup et cutoff de teardown partagent un lock/une linéarisation du dispatcher. Un close gagne avant le cutoff ou perd face au sweep final de destruction.
- Un échec de wakeup ne rollback pas un close déjà en file. Il est enregistré pour reporting/terminaison sur la loop.
- Les commandes de close sont draînées après le retour de `dispatchPending()`, hors upcall natif et avant les callbacks applicatifs. Les événements des fenêtres non `OPEN` sont abandonnés.
- Le teardown balaie toutes les fenêtres enregistrées, y compris `CLOSE_QUEUED` ; filtrer avec `openWindows()` les ferait fuiter.
- La destruction est best-effort dans l’ordre decoration -> toplevel -> xdg-surface -> surface. Chaque proxy est tenté, les échecs sont agrégés/rapportés sur la loop et aucun échec ne ramène à `CLOSE_QUEUED`.
- Les chemins d’échec de création conservent la fenêtre jusqu’à sa destruction en file ; les assertions wire attendent ce tour ultérieur.
- Les handles déjà empruntés par un renderer ne peuvent pas être révoqués. Le KDoc doit interdire leur usage après la fermeture logique. Le KDoc commun décrit cette garantie comme propre à Wayland, sans prétendre changer le contrat thread des autres backends.
- L’ordre de drain est `dispatchPending -> close queue -> mutations configure brutes -> tracker.drainBatch -> callbacks`. Le close passe donc avant tout `ackConfigure` ou commit d’une fenêtre déjà fermée logiquement.
- Le cutoff et le sweep final linéarisent aussi les fenêtres encore `OPEN` : le teardown les fait passer par `CLOSE_QUEUED`, puis `DESTROYING` et `CLOSED`. Après ce sweep, un `close()` tardif est un no-op idempotent ; il n’existe pas de destruction inline de secours sur un thread arbitraire après la sortie de boucle.
- Tant qu’aucun `WaylandWindow` n’existe, les proxies partiels de `createWindow` sont nettoyés sur le thread propriétaire. Dès qu’une fenêtre existe, y compris sur un échec d’installation, sa destruction passe par la file et le registry de close.

Fichiers probables : nouveau `WaylandCloseQueue.kt`, plus `WaylandEventLoop.kt`, `WaylandHost.kt`, `WaylandWindow.kt` et `Window.kt` pour le KDoc.

### 4.2 Dispatch et unwind

Les listeners configure copient uniquement des payloads primitifs dans des files brutes confinées à la loop. `ackConfigure`, les commits, l’exposition de surface et le futur re-clamp fixed-size s’exécutent après `dispatchPending()`, sur le thread de loop. Leurs échecs deviennent ainsi visibles dans le chemin d’unwind au lieu d’être isolés et simplement imprimés par kffi.

`awaitEvents` enveloppe chaque `prepareRead()` réussi dans un `try/finally`. Toute sortie sans `readEvents()` terminé tente `cancelRead()`, y compris poll, flush, wake, deadline et sortie exceptionnelle. L’appel est idempotent si `readEvents()` a déjà terminé. Une exception Kotlin observable du cancel rend la connexion inutilisable pour une autre loop ; le `wl_display_cancel_read` natif retourne `void` et kffi n’expose pas d’errno propre, donc cette limite reste documentée sans élargir la PR kffi de flush.

`runBlocking` utilise un accumulateur d’exceptions :

1. Arrêter les nouvelles soumissions et révoquer les producteurs sur le thread de loop.
2. Annuler tout prepared read et terminer le dispatch natif courant ; ne pas démarrer de nouveaux roundtrips pendant le teardown.
3. Draîner les commandes de close et détruire toutes les fenêtres enregistrées en tentant chaque cleanup.
4. Draîner inconditionnellement les files natives/commandes. La livraison applicative peut s’arrêter au premier callback en échec ; les événements applicatifs restants sont effacés.
5. Si `onStart` n’a pas abouti, nettoyer sans `onExit`. Sinon, tenter `onExit` au plus une fois.
6. Préserver l’exception primaire et attacher les échecs de cleanup en `suppressed`. Toujours vider les files et libérer l’état running sur le thread propriétaire.

Cette tranche ne crée pas de nouvelle garantie de callbacks cross-backend. Les méthodes `close()` de proxies kffi managés qui masquent des erreurs natives restent une limitation documentée et un chantier kffi ultérieur.

### 4.3 Flush et backpressure

La PR kffi remplace directement `flush(): Int` par le résultat typé suivant :

```text
Flushed | WouldBlock | Failed(errno)
```

L’errno est capturé immédiatement avec le pattern kffi `__errno_location`. Un retour natif positif ou nul donne `Flushed` ; `-1` avec `EAGAIN` donne `WouldBlock` ; toute autre errno donne `Failed(errno)`. Après `close()`, le résultat est `Failed(EBADF)` ; si le symbole natif ou la lecture d’errno est indisponible, il est `Failed(ENOSYS)`. Ces deux derniers codes sont documentés comme codes synthétiques locaux, et `flush` ne change pas la sémantique existante de `hasError`.

L’ancienne méthode est supprimée, sans alias ni API transitoire. La PR kffi migre la déclaration dans `WaylandClient.kt`, le call site de `WaylandClientIntegrationTest.kt` et les 13 call sites de `WaylandShmRetireWireProbe.kt` ; la PR Kadre de flush migre ceux de `WaylandEventLoop.kt`, `WaylandDecorationDriver.kt`, `WaylandResizeDriver.kt`, `VirtualPointerDrag.kt` et `WaylandLivenessDriver.kt`. Les `flush()` sans rapport, comme `System.out.flush()` et `WaylandInput.flush()`, ne sont pas touchés. `CHANGELOG.md` et le footer `BREAKING CHANGE` documentent le remplacement ; aucun dump ABI kffi n’est invoqué puisqu’il n’en existe pas à la base. Kadre ne consomme la nouvelle API qu’après le checkpoint de publication du snapshot.

Kadre garde la politique de control-flow dans `DisplayPoller`, plutôt que d’adopter le `pollForEvents` kffi à timeout infini et résultats collapsés. `DisplayPoller` gagne un `POLLOUT` conditionnel et un résultat portant des flags readable, writable et wake indépendants, tout en préservant les timeouts finis, EINTR, le drain du wake et les événements terminaux.

La loop utilise cet ordre :

```text
prepareRead -> flush -> poll(POLLIN [+ POLLOUT si WouldBlock] + wake)
             -> read si readable, sinon cancel
             -> dispatchPending -> close queue -> events bruts -> tracker -> deliver
```

Règles d’état :

- `WouldBlock` conserve les requêtes bufferisées et l’intérêt d’écriture ; jamais de busy-retry.
- Writable-only relance le flush sans appeler `readEvents`.
- Readable+writable traite les deux ; les flags terminaux priment sur `POLLOUT`.
- Wake et deadline annulent le prepared read sans oublier l’intérêt d’écriture.
- `Poll` et `WaitUntil` respectent leurs deadlines même si la sortie reste bloquée.
- Errno fatale de flush ou `POLLERR/HUP/NVAL` termine après cleanup du prepared read.

### 4.4 Configure et deadlines

Après le premier configure, une fenêtre non resizable reçoit `min = max = taille configurée`. Le `minSize` explicite n’est utilisé que pour une fenêtre resizable ; les attributs contradictoires ne sont pas combinés silencieusement. Les changements runtime de `resizable` conservent le clamp à la taille courante existant.

La deadline de décoration démarre au premier commit et utilise `ApplicationHost.now()`. L’échéance du poll est plafonnée par cette deadline afin de garantir le réveil même sans événement du compositeur. Après 5 secondes sans mode, le gate s’ouvre avec mode inconnu et un avertissement unique. Un mode réel ultérieur est enregistré, mais aucun mode SSD/CSD n’est inventé. Les tests fake-clock couvrent avant, à et après la deadline, y compris le réveil sans événement ; sway couvre le comportement normal de décoration.

`pollTimeoutMillis` utilise `remaining.inWholeMilliseconds.coerceAtLeast(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()` pour les reliquats positifs. Les reliquats nuls ou négatifs retournent 0.

## 5. Stratégie de vérification

Utiliser le TDD pour chaque PR : ajouter le test de régression, observer son échec pour la raison attendue, implémenter, puis observer son succès. Des adapters internes non publics encapsulent les opérations display et native-window afin que les fakes puissent injecter des échecs et enregistrer le thread appelant. Les logs wire d’un vrai compositeur prouvent l’ordre et la liveness, pas l’identité du thread.

- **PR 1 :** un burst de close concurrents produit une destruction en file sur le thread de loop enregistré ; `current == null` immédiat ; les appelants dupliqués ne voient pas de handle vivant ; races offer/signal/cutoff ; close pendant dispatch et unwind ; sweep final incluant les fenêtres close-queued. Ajouter un scénario sway borné close-marshal sous `Wait` avec preuves `WAYLAND_DEBUG` de l’ordre de destruction.
- **PR 2 :** injecter des échecs à poll, read, cancel, dispatch, mutation configure, callbacks applicatifs et destructeurs. Vérifier le cleanup du prepared read, l’ordre primary/suppressed, les files vides et la politique de callbacks. Le fake prouve le cancel ; le scénario sway vérifie qu’un unwind après `Created` se termine sans callback tardif ni wedge observable, sans exiger de nouvelle garantie multi-loop.
- **PR kffi :** tests purs de classification succès, `EAGAIN`, errno fatale et errno indisponible, vérification que l’errno n’est lue qu’après un échec et exactement une fois, migration des 14 call sites kffi, vérification qu’aucun appel à l’ancienne signature ne subsiste, mise à jour de `CHANGELOG.md` et documentation du `BREAKING CHANGE`, checks JVM existants et tests d’intégration Wayland.
- **PR 4 :** migration de tous les call sites Kadre listés en section 4.3, vérification qu’aucun appel à l’ancienne signature ne subsiste, fake `WouldBlock -> WouldBlock -> Flushed`, writable-only, read+write, wake/deadline et errno fatale. Un flood sway `SIGSTOP` puis `SIGCONT` est optionnel et borné par watchdog ; le fake fait autorité et aucun EAGAIN réel n’est revendiqué sans exécution.
- **PR 5 :** tests fake-clock purs pour l’arrondi sub-milliseconde et l’expiration de décoration ; tests fake-native du re-clamp au premier configure ; sway pour les comportements normaux de décoration et de fixed-size lorsque faisable.

Pour chaque PR Kadre, exécuter les tests JVM/ABI ciblés et la suite native Wayland existante. `PR policy`, `build-and-test` et `wayland-native` doivent être verts avant de marquer la PR prête. Pour la PR kffi, exécuter `:kffi-wayland:jvmTest`, `scripts/run-wayland-integration.sh` et sa CI requise ; ne pas invoquer de tâche ABI inexistante. Si Docker/sway est indisponible localement, le signaler et utiliser le job CI natif sans revendiquer d’exécution locale.

## 6. Revue et workflow de merge

1. Ouvrir les PR en draft pour une revue de tranche. Ne pas activer l’auto-merge.
2. Après approbation explicite de l’utilisateur, merger la PR 1 dans Kadre `master` avec squash.
3. Rebaser la PR 2 sur le nouveau `master` avec `rebase --onto`, la retargeter, la vérifier et la merger.
4. Merger la PR kffi de flush et attendre la publication de son snapshot.
5. Immédiatement après, rebaser et retargeter la PR Kadre de flush sur le dernier Kadre `master`, la vérifier contre le snapshot publié, puis la merger. Ces deux merges sont consécutifs pour limiter la fenêtre breaking acceptée ; ne pas publier Kadre entre les deux.
6. Rebaser, retargeter, vérifier et merger la PR configure/deadlines.

Aucun commit de merge et aucun push direct sur `master`. Suivre les Conventional Commits, templates de PR et checks requis de chaque dépôt. kffi interdit en outre les commits rédigés par un agent et les trailers `Co-authored-by` créditant un agent ; vérifier l’identité Git avant tout commit dans ce dépôt.

## 7. Critères d’acceptation de la tranche

- Le close asynchrone a une transition logique linéarisée et une destruction sur la loop par fenêtre, y compris teardown et échecs de création.
- Aucune mutation native configure ou destruction de proxy ne s’exécute dans un upcall natif.
- Chaque prepared read a une complétion ou une tentative d’annulation sur chaque sortie.
- Les exceptions primaires sont préservées et les échecs de cleanup visibles en suppressed.
- Le backpressure de flush ne busy-spinne pas et ne confond pas `EAGAIN` retryable avec une errno fatale.
- L’ancienne signature `flush(): Int` et tous ses call sites ont disparu de Kadre et kffi ; les checks ABI existants de Kadre passent, `CHANGELOG.md` et les notes `BREAKING CHANGE` sont à jour, et la fenêtre cross-repo acceptée est documentée.
- Les comportements fixed-size, timeout de décoration et sub-milliseconde correspondent aux politiques validées.
- Les scénarios natifs Wayland existants restent verts et chaque PR satisfait la policy et la CI de son dépôt.
- Les limitations résiduelles et tests optionnels non exécutés sont indiqués dans les notes de PR plutôt que présentés comme vérifiés.
