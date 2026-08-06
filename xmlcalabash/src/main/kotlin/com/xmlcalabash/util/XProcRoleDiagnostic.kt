package com.xmlcalabash.util

import net.sf.saxon.expr.parser.RoleDiagnostic

class XProcRoleDiagnostic(kind: Int, operation: String, operand: Int, errorCode: String? = null): RoleDiagnostic(kind, operation, operand, errorCode)  {
    val kkind = kind
    val koperand = operand
    val koperation = operation
    val kerrorCode = errorCode

    companion object {
        val OPTION = 110
        val VARIABLE = 111
        val WHEN = 112
        val VALUE_TEMPLATE = 113
        val MATCH = 114
    }

    override fun getMessage(): String {
        val name = koperation

        return when (kkind) {
            OPTION -> "value of option \$${name}"
            VARIABLE -> "value of variable \$${name}"
            WHEN -> "value of when test expression"
            VALUE_TEMPLATE -> "value template expression"
            MATCH -> "value of match expression"
            else -> super.getMessage()
        }
    }

}