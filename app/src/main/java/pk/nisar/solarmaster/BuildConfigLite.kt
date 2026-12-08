package pk.nisar.solarmaster

import android.content.Context

object BuildConfigLite {
    fun version(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }
}
