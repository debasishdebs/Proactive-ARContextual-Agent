package com.rokid.context.ai.classify

/**
 * Shadow mode for a new classifier (contract: PCA-experiments/data/classifier-contract.md): its answers are counted next to the existing rule's and never acted on. Counts only: no feature, label text beyond the
 * fixed outcome names, photo or name is kept. [promotable] is the owner-visible gate for the one-switch promotion: enough samples, the model is confident often enough, and where both answer they agree often enough.
 */
class ShadowStats(private val minSamples: Int = 200, private val minAnswered: Double = 0.6, private val minAgreement: Double = 0.9, private val minComparable: Int = 50) {
    var agree = 0; private set
    var disagree = 0; private set
    /** The model answered "unknown" (not confident or no margin). */
    var modelUnknown = 0; private set
    /** The rule had no answer, the model did (what the classifier would ADD). */
    var modelOnly = 0; private set
    var total = 0; private set
    /** Cases where the existing rule gave an answer: the only cases the model's coverage is judged on. */
    var ruleAnswered = 0; private set

    @Synchronized fun record(rule: String?, model: Classification) {
        total++; if (rule != null) ruleAnswered++
        when {
            model.label == null -> modelUnknown++
            rule == null -> modelOnly++
            rule == model.label -> agree++
            else -> disagree++
        }
    }

    private fun answered() = total - modelUnknown
    /** Of the cases where both answered: the share that agree (0 when none). */
    fun agreement(): Double = if (agree + disagree == 0) 0.0 else agree.toDouble() / (agree + disagree)
    fun answeredShare(): Double = if (total == 0) 0.0 else answered().toDouble() / total

    /** Where the rule answered, the share the model also answered (a model that stays "unknown" on the rule's cases is not ready, whatever it adds elsewhere). */
    fun coverageOnRuleCases(): Double = if (ruleAnswered == 0) 0.0 else comparable().toDouble() / ruleAnswered

    /** Both answered: the only cases that tell whether the model is RIGHT. `modelOnly` answers (the rule abstained) are what the model would ADD and need the owner's labelled evaluation, so they never help the gate. */
    fun comparable() = agree + disagree

    fun promotable(): Boolean = total >= minSamples && comparable() >= minComparable && coverageOnRuleCases() >= minAnswered && agreement() >= minAgreement

    fun summary(): String = "samples $total, answered ${(answeredShare() * 100).toInt()} %, agreement ${(agreement() * 100).toInt()} % (agree $agree, disagree $disagree, model only $modelOnly, unknown $modelUnknown)"
}
