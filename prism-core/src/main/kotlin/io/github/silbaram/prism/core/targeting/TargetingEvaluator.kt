package io.github.silbaram.prism.core.targeting

/** Implementations must be thread safe and reject rules they cannot evaluate. */
interface TargetingEvaluator {
    /** Validate without evaluating user data or executing a rule. */
    fun validateSyntax(condition: String)
    fun evaluate(rule: TargetingRule, context: UserContext): Boolean
}

class UnsupportedTargetingRuleException(message: String) : IllegalArgumentException(message)
