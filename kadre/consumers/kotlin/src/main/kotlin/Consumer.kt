import org.graphiks.kadre.application.SessionOutcome
import org.graphiks.kadre.diagnostics.KadreFailure
import org.graphiks.kadre.diagnostics.KadreResourceKind
import org.graphiks.kadre.diagnostics.KadreResult
import org.graphiks.kadre.diagnostics.flatMap
import org.graphiks.kadre.diagnostics.map
import org.graphiks.kadre.policy.KadrePolicies
import org.graphiks.kadre.policy.KadrePolicy

public object Consumer {
    public fun policyCopies(): List<KadrePolicy> = listOf(
        KadrePolicies.Default.copy(),
        KadrePolicies.Realtime.copy(),
        KadrePolicies.Recording.copy(),
    )

    public fun resultCombinators(value: Int): KadreResult<String> =
        KadreResult.Success(value)
            .map(Int::inc)
            .flatMap { incremented ->
                if (incremented > 0) {
                    KadreResult.Success(incremented.toString())
                } else {
                    KadreResult.Failure(KadreFailure.Closed(KadreResourceKind.Host))
                }
            }

    public fun rawInputResource(): KadreResourceKind = KadreResourceKind.RawInputAccess

    public fun describe(outcome: SessionOutcome): String = when (outcome) {
        SessionOutcome.Completed -> "completed"
        is SessionOutcome.Stopped -> "stopped:${outcome.reason}"
        is SessionOutcome.Failed -> "failed:${outcome.failure}"
    }

    /** Le noyau se consomme sans aucun opt-in : une spécification de fenêtre par défaut compile telle quelle. */
    public fun firstWindow(): org.graphiks.kadre.window.WindowSpec = org.graphiks.kadre.window.WindowSpec()
}
