package org.example.project.features.settings.presentation.components.voucher

import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.models.setup.VoucherSource
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.core.presentation.strings.getString
import org.example.project.core.presentation.strings.keys.EnumKeys

private const val SEEDED_DEFAULT_NAME = "Internal System Vouchers"

/**
 * The name to show for a voucher source. The seeded default is stored in English
 * ([SEEDED_DEFAULT_NAME]); display it in the UI language. A name the operator typed is shown as saved.
 */
fun VoucherSource.displayName(language: Language): String =
    if (type == VoucherSourceType.INTERNAL && name == SEEDED_DEFAULT_NAME) {
        getString(EnumKeys.voucherSourceDefaultName, language)
    } else {
        name
    }
