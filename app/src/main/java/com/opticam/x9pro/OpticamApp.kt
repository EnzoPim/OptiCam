package com.opticam.x9pro

import android.app.Application
import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Application subclass — registra exempção do hidden-API enforcement do Android 11+
 * ANTES de qualquer activity rodar. Sem isso, `declaredFields` filtra silenciosamente
 * o campo `mRequest` (anotado `@UnsupportedAppUsage`) em `CaptureRequest.Builder`,
 * e a reflection do `VendorTagHelper.getNativeMetadata()` retorna null.
 *
 * O `addHiddenApiExemptions("L")` libera todos os pacotes JVM (qualquer assinatura
 * que comece com "L", o que cobre tudo).
 */
class OpticamApp : Application() {

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.addHiddenApiExemptions("L")
            Log.i("OpticamApp", "Hidden-API exemption registrada (SDK ${Build.VERSION.SDK_INT})")
        }
    }
}
