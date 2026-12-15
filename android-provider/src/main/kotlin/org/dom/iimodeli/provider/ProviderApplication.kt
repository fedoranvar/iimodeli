package org.dom.iimodeli.provider

import android.app.Application
import org.dom.iimodeli.core.DownloadEngine
import org.dom.iimodeli.sdk.DownloadOwner

class ProviderApplication :
    Application(),
    DownloadOwner {
    override fun downloadEngine(): DownloadEngine = ProviderStore.get(this).downloads()
}
