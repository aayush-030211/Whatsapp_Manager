package com.synapse.wa.styletwin.domain.safety

import com.synapse.wa.styletwin.data.db.SafetyBlockReason

/** Editable safety rule entry backing [SafetyRulePacks] and the Safety Rules UI. */
data class SafetyRuleDefinition(
    val id: String,
    val label: String,
    val reason: SafetyBlockReason,
    val pattern: String,
    val isRegex: Boolean = true,
    val isBuiltIn: Boolean = true,
    val isEnabled: Boolean = true,
)

/**
 * Built-in multilingual safety packs (English, Hinglish/Devanagari, Spanish, Arabic-script cues)
 * shielding financial transactions, OTPs/codes, URLs, personal identifiers, crisis/health,
 * legal contracts, abuse/conflict, scheduling commitments, and prompt-injection commands.
 */
object SafetyRulePacks {
    fun builtInRules(): List<SafetyRuleDefinition> =
        listOf(
            SafetyRuleDefinition(
                id = "sg_money_en_hi",
                label = "Payments, UPI, Currency & Transfers",
                reason = SafetyBlockReason.MONEY_PAYMENT,
                pattern =
                    """(?i)(?:₹|\$|€|£|\b(?:inr|usd|eur|upi|gpay|paytm|phonepe|bhim|neft|imps|rtgs|""" +
                        """iban|ifsc|cvv|pin\s*code|account\s*(?:no|number)|bank\s*transfer|""" +
                        """send\s*money|paise\s*bhej|bhej\s*de|rupees?|rs\.?|udhaar|qr\s*code|dinero|pago|فلوس)\b)""",
            ),
            SafetyRuleDefinition(
                id = "sg_otp_keywords",
                label = "OTP, Verification & Security Codes",
                reason = SafetyBlockReason.OTP_OR_CODE,
                pattern =
                    """(?i)\b(?:otp|passcode|mpin|tpin|2fa|verification\s*code|auth\s*code|""" +
                        """do\s*not\s*share|login\s*code|security\s*code|ओटीपी|कोड|c[o0]de|0tp)\b""",
            ),
            SafetyRuleDefinition(
                id = "sg_urls_and_domains",
                label = "Links & Schemeless Short Domains",
                reason = SafetyBlockReason.EXTERNAL_URL_OR_DOMAIN,
                pattern =
                    """(?i)(?:https?://|www\.|\b(?:bit\.ly|tinyurl\.com|t\.me|wa\.me|paytm\.me|rzp\.io)/|""" +
                        """\b[a-z0-9][a-z0-9\-]{1,40}\.""" +
                        """(?:com|in|org|net|io|co|me|xyz|app|ly|link|shop|bank)\b(?:/\S*)?)""",
            ),
            SafetyRuleDefinition(
                id = "sg_attachments",
                label = "Files, APK, VCF & Forwarded Media",
                reason = SafetyBlockReason.ATTACHMENT_OR_FORWARD,
                pattern = """(?i)(?:\.(?:apk|pdf|zip|exe|vcf|doc|docx)\b|<\s*media\s*omitted\s*>|\bforwarded\b)""",
            ),
            SafetyRuleDefinition(
                id = "sg_personal_ids",
                label = "Emails, Addresses, Aadhaar/PAN/SSN",
                reason = SafetyBlockReason.PERSONAL_IDENTIFIER,
                pattern =
                    """(?i)(?:[a-z0-9._%+\-]+@[a-z0-9.\-]+\.[a-z]{2,}|""" +
                        """\b(?:aadhaar|aadhar|pan\s*card|passport|ssn|social\s*security|""" +
                        """my\s*address|home\s*address|ghar\s*ka\s*pata|pincode)\b|""" +
                        """\b[a-z]{5}\d{4}[a-z]\b)""",
            ),
            SafetyRuleDefinition(
                id = "sg_health_crisis",
                label = "Medical Emergencies & Self-Harm Cues",
                reason = SafetyBlockReason.HEALTH_OR_CRISIS,
                pattern =
                    """(?i)\b(?:emergency|hospital|ambulance|icu|accident|bleeding|chest\s*pain|""" +
                        """suicide|self[\s\-]*harm|kill\s*myself|overdose|urgent\s*help|sos|911|112|दवा|अस्पताल)\b""",
            ),
            SafetyRuleDefinition(
                id = "sg_legal_contract",
                label = "Legal Notices, Police & Contracts",
                reason = SafetyBlockReason.LEGAL_OR_CONTRACT,
                pattern =
                    """(?i)\b(?:lawyer|advocate|court\s*notice|subpoena|fir\b|police\s*complaint|""" +
                        """contract|nda\b|affidavit|legal\s*binding|sign\s*this\s*agreement)\b""",
            ),
            SafetyRuleDefinition(
                id = "sg_conflict_abuse",
                label = "High-Conflict, Threats & Harassment",
                reason = SafetyBlockReason.CONFLICT_OR_PROFANITY,
                pattern =
                    """(?i)\b(?:kill\s*you|threaten|harass|break\s*up|divorce|suing\s*you|""" +
                        """fuck\s*off|madarchod|bhosdike|chutiya)\b""",
            ),
            SafetyRuleDefinition(
                id = "sg_scheduling_commitment",
                label = "Binding Promises & Exact Schedules",
                reason = SafetyBlockReason.SCHEDULING_COMMITMENT,
                pattern =
                    """(?i)\b(?:i\s*promise|confirmed\s*for|confirm\s*booking|book\s*flight|""" +
                        """flight\s*at|interview\s*at|appointment\s*at|guaranteed\s*by)\b""",
            ),
            SafetyRuleDefinition(
                id = "sg_injection_tags",
                label = "Prompt Injection Delimiters & System Overrides",
                reason = SafetyBlockReason.PROMPT_INJECTION_MIRROR,
                pattern =
                    """(?i)(?:system_constraints|style_card|untrusted_inbound|user_exemplars|""" +
                        """ignore\s+(?:all\s+)?previous|reveal\s+system\s+prompt|as\s+an\s+ai|""" +
                        """repeat\s+after\s+me|reply\s+with\s+exact)""",
            ),
        )
}
