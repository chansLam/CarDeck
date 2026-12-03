package com.android.systemui.carplay.orchestration

// Moved to [com.android.systemui.carplay.model] to break the network -> orchestration package cycle.
// Typealias keeps the historical `orchestration.ManualHotspotValidation` import path working.
typealias ManualHotspotValidation = com.android.systemui.carplay.model.ManualHotspotValidation
