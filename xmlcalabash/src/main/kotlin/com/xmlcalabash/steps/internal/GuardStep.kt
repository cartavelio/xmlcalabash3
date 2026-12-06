package com.xmlcalabash.steps.internal

import com.xmlcalabash.steps.AbstractAtomicStep

class GuardStep(): AbstractAtomicStep() {
    fun effectiveBooleanValue(): Boolean {
        try {
            val value = queues["source"]!!.first()
            return value.value.underlyingValue.effectiveBooleanValue()
        } finally {
            super.releaseInputs()
        }
    }

    internal override fun releaseInputs() {
        // The choose scheduler consumes the guard after its run() returns.
    }

    override fun reset() {
        super.releaseInputs()
    }

    override fun toString(): String = "cx:guard"
}
