package fi.ropi.kitka

import android.app.admin.DeviceAdminReceiver

/**
 * Device admin with no policies. Its only job: Android will not uninstall
 * FinalApp while it is active, so deleting the app in a weak moment takes
 * a deliberate trip through Settings instead of one tap.
 */
class AdminReceiver : DeviceAdminReceiver()
