package com.android.systemui.carplay

import androidx.core.content.FileProvider

/** Dedicated FileProvider for sharing private diagnostic reports safely across apps. */
class DiagnosticReportProvider : FileProvider()
