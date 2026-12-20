// Static contract checks for the Android background-sync / encryption work.
// These guard against regressions that a JVM-less CI web job can still see:
// the worker must not return to a no-op, history must stay encrypted at rest
// with legacy migration, and release builds must stay non-debuggable.
const fs = require('fs');
const path = require('path');
const root = path.join(__dirname, '..');
const read = (p) => fs.readFileSync(path.join(root, p), 'utf8');
let passed = 0;
function check(name, condition) {
  if (!condition) { console.error('FAIL ' + name); process.exit(1); }
  passed++; console.log('PASS ' + name);
}
const healthSync = read('android/app/src/main/java/gr/seemsfunny/activitybridge/HealthSync.kt');
const main = read('android/app/src/main/java/gr/seemsfunny/activitybridge/MainActivity.kt');
const dashboard = read('android/app/src/main/java/gr/seemsfunny/activitybridge/DashboardActivity.kt');
const manifest = read('android/app/src/main/AndroidManifest.xml');
const gradle = read('android/app/build.gradle.kts');
const webApp = read('android/app/src/main/java/gr/seemsfunny/activitybridge/WebAppActivity.kt');
const cloud = read('android/app/src/main/java/gr/seemsfunny/activitybridge/ActivityCloud.kt');

check('worker is not a no-op', !healthSync.includes('background uploads are disabled'));
check('worker runs the manual-sync payload', healthSync.includes('HealthReader.dailySteps(hc, 7)') && healthSync.includes('syncConnectedDestinations(context, daily)'));
check('periodic work enqueued with network constraint', healthSync.includes('enqueueUniquePeriodicWork') && healthSync.includes('NetworkType.CONNECTED'));
check('backoff configured', healthSync.includes('BackoffPolicy.EXPONENTIAL'));
check('background merge is generation-guarded', healthSync.includes('background = true'));
check('history encrypted with Keystore AES-GCM', healthSync.includes('activity-encrypted-v1:') && healthSync.includes('AES/GCM/NoPadding') && healthSync.includes('AndroidKeyStore'));
check('legacy plaintext migration present', healthSync.includes('Legacy plaintext history') && healthSync.includes('writeEncrypted(context, parsed)'));
check('merge writes encrypted only', healthSync.includes('writeEncrypted(context, result)') && !healthSync.includes('result.toString().toByteArray'));
check('background permission declared', manifest.includes('android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND'));
check('background permission requested from existing button', main.includes('READ_HEALTH_DATA_IN_BACKGROUND'));
check('app no longer disables sync on launch', !main.includes('PrivateStore.setEnabled(this, false)'));
check('clearing history cancels background sync', main.includes('BackgroundSync.cancel(this)'));
check('release build explicitly non-debuggable', gradle.includes('isDebuggable = false'));
check('webview mixed content blocked', dashboard.includes('MIXED_CONTENT_NEVER_ALLOW'));
check('webview third-party cookies blocked', dashboard.includes('setAcceptThirdPartyCookies(web,false)'));
check('Zelda device credential exposed through origin-scoped WebMessageListener', webApp.includes('addWebMessageListener') && webApp.includes('isMainFrame') && webApp.includes('sourceOrigin.host == "seemsfunny21.github.io"'));
check('native WebView accepts only the selected app path', webApp.includes('uri.path?.startsWith(trustedPath) == true'));
check('native bridge exposes the encrypted Zelda device token', cloud.includes('fun getZeldaDeviceTokenForWeb(context: Context)') && webApp.includes('getZeldaDeviceTokenForWeb(this)'));
check('remembered Zelda player session is encrypted separately from the device token', cloud.includes('ZELDA_PLAYER_TOKEN = "zelda-player-session-token"') && cloud.includes('saveZeldaPlayerTokenFromWeb') && cloud.includes('getZeldaPlayerTokenForWeb') && cloud.includes('clearZeldaPlayerTokenFromWeb'));
check('origin-scoped WebView bridge supports player-token restore/save/clear', webApp.includes('messageData == "getSessionTokens"') && webApp.includes('savePlayerToken:') && webApp.includes('clearPlayerToken') && webApp.includes('isMainFrame'));
check('stable release version is 2.5 code 25', gradle.includes('versionCode = 25') && gradle.includes('versionName = "2.5"'));
check('WebView zoom gestures cannot swallow game taps', webApp.includes('setSupportZoom(false)') && webApp.includes('builtInZoomControls = false') && dashboard.includes('setSupportZoom(false)'));
check('logo and boss videos autoplay in WebView', webApp.includes('mediaPlaybackRequiresUserGesture = false'));
check('WebView touch focus only requested when unfocused', webApp.includes('if (!view.isFocused) view.requestFocus()'));
check('rotation does not recreate Zelda WebView', manifest.includes('smallestScreenSize|screenLayout|density'));
check('WebView renderer crash reloads instead of freezing', webApp.includes('onRenderProcessGone'));
const widget = read('android/app/src/main/java/gr/seemsfunny/activitybridge/ZeldaWidget.kt');
const widgetInfo = read('android/app/src/main/res/xml/zelda_widget_info.xml');
check('widget providers registered in manifest', manifest.includes('.ZeldaWidgetSmallProvider') && manifest.includes('.ZeldaWidgetMediumProvider') && manifest.includes('.ZeldaWidgetLargeProvider') && manifest.includes('.ZeldaWidgetBattleProvider'));
check('widget updates hourly for lower battery', widgetInfo.includes('updatePeriodMillis="3600000"'));
const widgetSmallInfo = read('android/app/src/main/res/xml/zelda_widget_small_info.xml');
const widgetLargeInfo = read('android/app/src/main/res/xml/zelda_widget_large_info.xml');
const widgetBattleInfo = read('android/app/src/main/res/xml/zelda_widget_battle_info.xml');
check('widget sizes 1x4 2x4 4x4 battle', widgetSmallInfo.includes('targetCellHeight="1"') && widgetInfo.includes('targetCellHeight="2"') && widgetLargeInfo.includes('targetCellHeight="4"') && widgetBattleInfo.includes('widget_zelda_battle'));
check('widget manual refresh separate from open tap', widget.includes('ACTION_REFRESH') && widget.includes('R.id.widget_refresh') && widget.includes('R.id.widget_root'));
check('widget bonus thresholds', widget.includes('500L, 1000L, 1500L, 2000L') && widget.includes('widget_bonus_2000'));
check('widget fog map and battle chronicle fallback', widget.includes('mapBitmap') && widget.includes('battleActive') && widget.includes('chronicleExcerpt') && widget.includes('Χρονικό'));
check('widget JSON bridge account switch clears old player', webApp.includes('saveStateJson') && widget.includes('KEY_PLAYER'));
check('widget tap opens Zelda', widget.includes('WebAppActivity.APP_ZELDA') && widget.includes('setOnClickPendingIntent'));
check('widget shows steps goal progress only', widget.includes('βήματα') && widget.includes('Στόχος ') && !widget.includes('HeartRate') && !widget.includes('Sleep'));
check('widget clear message without permission', widget.includes('Χρειάζεται άδεια βημάτων'));
check('widget refreshes after background sync', healthSync.includes('ZeldaWidget.updateAll(context)'));
check('Zelda bridge can save real widget goal', webApp.includes('saveWidgetGoal:') && widget.includes('fun saveGoal'));
check('widget transparent option per widget', widget.includes('transparent_') && widget.includes('ZeldaWidgetConfigActivity') && manifest.includes('APPWIDGET_CONFIGURE'));
check('widget chapter area bridge', webApp.includes('saveWidgetState:') && widget.includes('KEY_CHAPTER') && widget.includes('KEY_AREA'));
check('widget clearState removes every player key', widget.includes('fun clearState(context: Context)') && ['KEY_PLAYER','KEY_GOAL','KEY_CHAPTER','KEY_AREA','KEY_BONUS_CLAIMED','KEY_MAP_WORLD','KEY_MAP_X','KEY_MAP_Y','KEY_VISITED','KEY_BATTLE_ACTIVE','KEY_BATTLE_ENEMY','KEY_BATTLE_CHANCE','KEY_BATTLE_TARGET','KEY_CHRONICLE_TITLE','KEY_CHRONICLE_EXCERPT'].every(k => widget.includes(k)) && widget.includes('editor.remove(it)'));
check('widget clear keeps device steps and transparent option', !widget.split('fun clearState')[1].split('fun isTransparent')[0].includes('KEY_STEPS') && !widget.split('fun clearState')[1].split('fun isTransparent')[0].includes('transparent_'));
check('bridge clearWidgetState handler replies cleared', webApp.includes('messageData == "clearWidgetState"') && webApp.includes('widgetStateCleared'));
check('logout clearPlayerToken also clears widget', webApp.split('messageData == "clearPlayerToken"')[1].includes('ZeldaWidget.clearState(this)'));
const updater = read('android/app/src/main/java/gr/seemsfunny/activitybridge/AppUpdater.kt');
const filePaths = read('android/app/src/main/res/xml/file_paths.xml');
check('update check throttled on app open and daily background', updater.includes('CHECK_INTERVAL_MS = 6L') && updater.includes('PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)') && main.includes('AppUpdater.schedule(this)') && main.includes('AppUpdater.check(this@MainActivity)'));
check('update notification and manual button', updater.includes('NotificationCompat.Builder') && updater.includes('ACTION_SHOW_UPDATE') && main.includes('Έλεγχος αναβάθμισης Activity') && main.includes('Ειδοποιήσεις αναβάθμισης'));
check('update metadata flavor apk and hash', updater.includes('BuildConfig.UPDATE_METADATA') && gradle.includes('releases/download/latest/activity.apk') && gradle.includes('releases/download/latest/zelda.apk') && updater.includes('sha256(tempFile)'));
check('update verifies package version and same signing certificate', updater.includes('archive.packageName == context.packageName') && updater.includes('archiveCerts == installedCerts') && updater.includes('GET_SIGNING_CERTIFICATES'));
check('update install permission and file provider scoped to downloads', manifest.includes('REQUEST_INSTALL_PACKAGES') && manifest.includes('androidx.core.content.FileProvider') && filePaths.includes('external-files-path') && filePaths.includes('path="Download/"'));
check('flavor labels Activity and Ζelda', gradle.includes('manifestPlaceholders["appLabel"] = "Αctivity"') && gradle.includes('manifestPlaceholders["appLabel"] = "Ζelda"') && manifest.includes('android:label="${appLabel}"'));
check('separate applicationIds', gradle.includes('applicationId = "gr.seemsfunny.activitybridge"') && gradle.includes('applicationId = "gr.seemsfunny.zelda"'));
check('web bridge openHealthConnectSettings requests Health Connect permission directly', webApp.includes('messageData == "openHealthConnectSettings"') && webApp.includes('requestHealthPermissions.launch') && webApp.includes('healthPermissionGranted') && webApp.includes('healthPermissionDenied'));
check('step settings requests steps plus background permission', main.includes('requestCloudSteps.launch(setOf(stepsPermission, backgroundPermission))'));
check('direct launch only zelda flavor', main.includes('BuildConfig.DIRECT_ZELDA && intent?.action == android.content.Intent.ACTION_MAIN'));
check('updater flavor own apk only', gradle.includes('zelda-update.json') && gradle.includes('activity-update.json') && updater.includes('BuildConfig.UPDATE_APK_URL') && updater.includes('require(update.apkUrl == APK_URL)'));
console.log(passed + ' android contract tests passed');

const activityManifest = read('android/app/src/activity/AndroidManifest.xml');
const zeldaManifest = read('android/app/src/zelda/AndroidManifest.xml');
check('activity launcher is choice dashboard', activityManifest.includes('.MainActivity') && activityManifest.includes('LAUNCHER'));
check('zelda launcher opens game directly', zeldaManifest.includes('.WebAppActivity') && zeldaManifest.includes('LAUNCHER'));
check('zelda first open asks health before intro load', webApp.includes('health_permission_asked') && webApp.includes('pendingStartUrl = startUrl') && webApp.indexOf('health_permission_asked') < webApp.lastIndexOf('webView.loadUrl(startUrl)'));
