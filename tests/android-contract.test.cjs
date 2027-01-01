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
check('update metadata flavor apk and hash', updater.includes('BuildConfig.UPDATE_METADATA') && gradle.includes('releases/download/latest/activity.apk') && updater.includes('sha256(tempFile)'));
check('update verifies package version and same signing certificate', updater.includes('archive.packageName == context.packageName') && updater.includes('archiveCerts == installedCerts') && updater.includes('GET_SIGNING_CERTIFICATES'));
check('update install permission and file provider scoped to downloads', manifest.includes('REQUEST_INSTALL_PACKAGES') && manifest.includes('androidx.core.content.FileProvider') && filePaths.includes('external-files-path') && filePaths.includes('path="Download/"'));
check('activity label unchanged', gradle.includes('manifestPlaceholders["appLabel"] = "Αctivity"') && manifest.includes('android:label="${appLabel}"'));
check('activity applicationId unchanged', gradle.includes('applicationId = "gr.seemsfunny.activitybridge"') && !gradle.includes('create("zelda")'));
check('web bridge openHealthConnectSettings requests Health Connect permission directly', webApp.includes('messageData == "openHealthConnectSettings"') && webApp.includes('requestHealthPermissions.launch') && webApp.includes('healthPermissionGranted') && webApp.includes('healthPermissionDenied'));
check('step settings requests steps plus background permission', main.includes('requestCloudSteps.launch(setOf(stepsPermission, backgroundPermission))'));
check('direct launch only zelda flavor', main.includes('BuildConfig.DIRECT_ZELDA && intent?.action == android.content.Intent.ACTION_MAIN'));
check('activity updater own apk only', gradle.includes('activity-update.json') && updater.includes('BuildConfig.UPDATE_APK_URL') && updater.includes('require(update.apkUrl == APK_URL)'));
// ---- Ζelda standalone module (:zelda, rebuilt from scratch, v4.0) ----
const zBase = 'android/zelda/src/main/java/gr/seemsfunny/activitybridge/';
const zGradle = read('android/zelda/build.gradle.kts');
const zManifest = read('android/zelda/src/main/AndroidManifest.xml');
const zWeb = read(zBase + 'WebAppActivity.kt');
const zMain = read(zBase + 'MainActivity.kt');
const zHealth = read(zBase + 'HealthData.kt');
const zCloud = read(zBase + 'ZeldaCloud.kt');
const zUpdater = read(zBase + 'AppUpdater.kt');
const zWidget = read(zBase + 'ZeldaWidget.kt');
const settings = read('android/settings.gradle.kts');

check('zelda is a separate module beside activity', settings.includes('include(":app")') && settings.includes('include(":zelda")'));
check('zelda package label version upgrade over 4.8', zGradle.includes('applicationId = "gr.seemsfunny.zelda"') && zGradle.includes('versionCode = 40') && zGradle.includes('versionName = "4.9"') && zManifest.includes('android:label="Ζelda"'));
check('zelda release non-debuggable v1 v2 signing', zGradle.includes('isDebuggable = false') && zGradle.includes('enableV1Signing = true') && zGradle.includes('enableV2Signing = true'));
check('activity version stays 2.5 code 25', gradle.includes('versionCode = 25') && gradle.includes('versionName = "2.5"'));
const activityManifest = read('android/app/src/activity/AndroidManifest.xml');
check('activity launcher is choice dashboard', activityManifest.includes('.MainActivity') && activityManifest.includes('LAUNCHER'));
check('zelda launcher opens game directly', zManifest.includes('WebAppActivity') && zManifest.includes('android.intent.action.MAIN') && zManifest.includes('android.intent.category.LAUNCHER') && zWeb.includes('https://seemsfunny21.github.io/zeldatraveler/'));
check('zelda module has no voltes or activity launcher UI', !zWeb.includes('voltes') && !zMain.includes('Ποδηλασία') && !zManifest.includes('android:host="connect"'));
check('zelda first open asks health before intro load', zWeb.includes('health_permission_asked') && zWeb.includes('pendingStartUrl = ZELDA_URL') && zWeb.includes('healthPromptActive = true') && zWeb.includes('runUpdateGateThenLoad()') && zWeb.includes('loadPendingGame()') && zWeb.includes('requestHealthPermissions.launch(missing)'));
check('zelda refusal opens game and settings re-asks', zWeb.includes('pendingStartUrl != null && !gameLoaded') && zWeb.includes('data == "openHealthConnectSettings"') && zWeb.includes('healthPermissionGranted') && zWeb.includes('healthPermissionDenied'));
const healthPerms = ['READ_STEPS','READ_DISTANCE','READ_FLOORS_CLIMBED','READ_ELEVATION_GAINED','READ_ACTIVE_CALORIES_BURNED','READ_TOTAL_CALORIES_BURNED','READ_EXERCISE','READ_SLEEP','READ_HEART_RATE','READ_RESTING_HEART_RATE','READ_HEART_RATE_VARIABILITY','READ_OXYGEN_SATURATION','READ_RESPIRATORY_RATE','READ_VO2_MAX','READ_SPEED','READ_HEALTH_DATA_IN_BACKGROUND'];
check('zelda declares exactly the agreed health permissions', healthPerms.every(p => zManifest.includes('android.permission.health.' + p)) && (zManifest.match(/android\.permission\.health\./g) || []).length === healthPerms.length);
check('zelda asks no sensitive or write health data', !/READ_(WEIGHT|BLOOD|BODY|NUTRITION|HYDRATION|MENSTRUATION|EXERCISE_ROUTE|HEALTH_DATA_HISTORY)/.test(zManifest) && !zManifest.includes('WRITE_'));
check('zelda health types match manifest set', ['StepsRecord','DistanceRecord','FloorsClimbedRecord','ElevationGainedRecord','ActiveCaloriesBurnedRecord','TotalCaloriesBurnedRecord','ExerciseSessionRecord','SleepSessionRecord','HeartRateRecord','RestingHeartRateRecord','HeartRateVariabilityRmssdRecord','OxygenSaturationRecord','RespiratoryRateRecord','Vo2MaxRecord','SpeedRecord'].every(n => zHealth.includes(n + '::class')));
check('zelda steps aggregate sync unchanged contract', zHealth.includes('StepsRecord.COUNT_TOTAL') && zCloud.includes('"zeldaDeviceSync"') && zCloud.includes('"exchangeZeldaDevicePairCode"') && zHealth.includes('PeriodicWorkRequestBuilder<HealthSyncWorker>(6, TimeUnit.HOURS)'));
check('zelda sleep and vitals local encrypted plus bridge summary', zHealth.includes('"sleep"') && zHealth.includes('activity-private-v1.json') && zHealth.includes('activity-encrypted-v1:') && zWeb.includes('data == "getHealthSummary"') && zHealth.includes('sleepLastMinutes'));
check('zelda upgrade keeps tokens storage and components', zCloud.includes('"activity-cloud-secure"') && zCloud.includes('"zelda-device-token"') && zCloud.includes('"zelda-player-session-token"') && zCloud.includes('voltes.activity.member.v1') && zManifest.includes('gr.seemsfunny.activitybridge.WebAppActivity') && zManifest.includes('gr.seemsfunny.activitybridge.ZeldaWidgetSmallProvider'));
check('zelda bridge contract messages preserved', ['checkHealthPermission','openHealthConnectSettings','getDeviceToken','getSessionTokens','savePlayerToken:','saveWidgetGoal:','saveWidgetState:','clearWidgetState','clearPlayerToken','healthPermissionGranted','playerTokenSaved','widgetStateSaved'].every(m => zWeb.includes(m)));
check('zelda checkHealthPermission silent real steps check', (() => { const seg = zWeb.split('data == "checkHealthPermission"')[1].split('data == "openHealthConnectSettings"')[0]; return seg.includes('getGrantedPermissions()') && seg.includes('ZeldaHealthPermissions.steps in granted') && seg.includes('healthPermissionGranted') && seg.includes('healthPermissionDenied') && !seg.includes('requestHealthPermissions.launch') && !seg.includes('syncHealthNow'); })());
check('zelda bridge origin scoped main frame only', zWeb.includes('addWebMessageListener') && zWeb.includes('isMainFrame') && zWeb.includes('sourceOrigin.host != TRUSTED_HOST') && zWeb.includes('MIXED_CONTENT_NEVER_ALLOW'));
check('zelda updater only zelda apk verified', zUpdater.includes('zelda-update.json') && zUpdater.includes('https://github.com/seemsfunny21/zeldatraveler/releases/download/latest/zelda.apk') && zUpdater.includes('api.github.com/repos/seemsfunny21/zeldatraveler/releases/tags/latest') && !zUpdater.includes('applications/releases') && !zUpdater.includes('activity.apk') && zUpdater.includes('archiveCerts == installedCerts'));
check('zelda update prompt every opening no throttle', !zUpdater.includes('CHECK_INTERVAL_MS') && zUpdater.includes('Νέα έκδοση Ζelda') && zUpdater.includes('setPositiveButton("Αναβάθμιση")') && zUpdater.includes('setNegativeButton("Αργότερα"') && zUpdater.includes('PROMPT_COOLDOWN_MS') && zWeb.split('override fun onResume()')[1].includes('AppUpdater.onHostResume(this)') && zWeb.split('override fun onResume()')[1].includes('AppUpdater.checkOnLaunch(this)'));
check('zelda widgets preserved providers and keys', zWidget.includes('class ZeldaWidgetSmallProvider') && zWidget.includes('class ZeldaWidgetBattleProvider') && zWidget.includes('"activity-widget"') && zManifest.includes('ZeldaWidgetConfigActivity'));
check('zelda deep links pairing and steps only', zManifest.includes('android:host="zelda-connect"') && zManifest.includes('android:host="steps"') && zMain.includes('exchangeDevicePairCode'));
check('assembleZelda tasks build the new module', gradle.includes('tasks.register("assembleZeldaDebug") { dependsOn(":zelda:assembleDebug") }') && gradle.includes('tasks.register("assembleZeldaRelease") { dependsOn(":zelda:assembleRelease") }'));

check('zelda prompt gate single decision states', ['GateState','CHECKING','PROMPT','DOWNLOADING','EXTERNAL_PERMISSION','INSTALLER','ERROR_PROMPT','isGateActive','isExternalActive','pendingResolved'].every(m => zUpdater.includes(m)));
check('zelda update prompt non-cancelable decision', zUpdater.includes('.setCancelable(false)') && zUpdater.includes('setCanceledOnTouchOutside(false)') && zUpdater.includes('gateState = GateState.PROMPT'));
check('zelda allow-from-source stays until return decision', zUpdater.includes('gateState = GateState.EXTERNAL_PERMISSION') && zUpdater.includes('ACTION_MANAGE_UNKNOWN_APP_SOURCES') && zUpdater.includes('showInstallPermissionPrompt') && zUpdater.includes('Allow from this source') && zUpdater.includes('Άνοιγμα άδειας'));
check('zelda installer return resolves gate once', zUpdater.includes('GateState.INSTALLER ->') && zUpdater.includes('clearPending(activity)') && zUpdater.includes('resolveGate()'));
check('zelda chronicle loads first update hidden parallel', zWeb.includes('Cache/Chronicle first') && zWeb.includes('loadPendingGame()') && zWeb.includes('visibility = View.GONE') && zWeb.includes('AppUpdater.checkOnLaunch(this) { processQueuedAfterGate() }'));
check('zelda installer pending resumed retry hidden download', zUpdater.includes('Lifecycle.State.RESUMED') && zUpdater.includes('putBoolean(PENDING, true)') && !zUpdater.includes('Λήψη και έλεγχος της νέας έκδοσης'));
check('zelda pairing intent queued behind prompt gate', zWeb.includes('pendingPairingIntent = pairing') && zWeb.includes('pendingPairingIntent = queued') && zWeb.includes('processQueuedAfterGate'));
check('zelda sync health queue behind gate', zWeb.includes('pendingSyncAfterGate = true') && zWeb.includes('pendingHealthRequest = true') && zWeb.includes('promptGateActive() || !gameLoaded'));
check('zelda resume external decision handled alone', (() => { const seg = zWeb.split('override fun onResume()')[1].split('private fun showLoadError')[0]; return seg.indexOf('AppUpdater.onHostResume(this)') < seg.indexOf('AppUpdater.checkOnLaunch(this)') && seg.includes('externalHandled || promptGateActive()'); })());
check('zelda pairing activity never covers external prompt', zMain.includes('healthPromptActive') && zMain.includes('pendingOpenGame = true') && zMain.includes('AppUpdater.isGateActive()') && zMain.includes('Lifecycle.State.RESUMED'));

check('health range clamped never throws startTime', zHealth.includes('maxOf(end.toEpochMilli(), startMs + 1)') && !zHealth.includes('require(startMs < endMs)') && healthSync.includes('maxOf(end.toEpochMilli(), startMillis + 1)'));
check('daily aggregate per-day fallback keeps other days', zHealth.includes('aggregateSteps(hc, dayStart, dayEnd)') && zHealth.includes('candidateEndMs') && zHealth.includes('steps fallback') && healthSync.includes('candidateEnd') && healthSync.includes('steps fallback'));
check('optional health reads isolated', (zHealth.match(/runCatching \{ read</g) || []).length >= 12);
check('pairing sync failure opens game no raw error', !zMain.includes('status.text = e.message') && !/status\.text = "[^"]+"/.test(zMain));
check('no update or steps check text visible', !zWeb.includes('Έλεγχος αναβάθμισης') && !zMain.includes('Συγχρονισμός βημάτων') && zWeb.includes('gateOverlay'));
check('hidden bridge pairing, no black pairing screen', zWeb.includes('pairDevice:') && zWeb.includes('devicePaired:') && zWeb.includes('exchangeDevicePairCode') && !zMain.includes('Color.BLACK') && !zMain.includes('postDelayed(runnable, 900)'));
// ---- Battle reminder notifications removed end-to-end; updates kept ----
const fsExists = (p) => fs.existsSync(path.join(root, p));
check('battle reminder worker deleted in both modules',
  !fsExists('android/app/src/main/java/gr/seemsfunny/activitybridge/ZeldaBattleReminderWorker.kt') &&
  !fsExists('android/zelda/src/main/java/gr/seemsfunny/activitybridge/ZeldaBattleReminderWorker.kt'));
check('no battle reminder bridge or permission request in either WebAppActivity',
  !webApp.includes('setBattleReminderCount') && !zWeb.includes('setBattleReminderCount') &&
  !webApp.includes('requestBattleNotification') && !zWeb.includes('requestBattleNotification') &&
  !webApp.includes('syncNativeBattleReminders') && !zWeb.includes('syncNativeBattleReminders'));
check('legacy battle reminder work/notification/channel cancelled on upgrade',
  webApp.includes('LegacyBattleReminderCleanup.run(this)') && zWeb.includes('LegacyBattleReminderCleanup.run(this)'));
const zCleanup = read('android/zelda/src/main/java/gr/seemsfunny/activitybridge/LegacyBattleReminderCleanup.kt');
check('legacy cleanup cancels work, notification and channel only',
  zCleanup.includes('cancelUniqueWork("zelda-battle-reminder")') && zCleanup.includes('cancel(2805)') &&
  zCleanup.includes('deleteNotificationChannel("zelda_battle_reminders")'));
check('update notifications kept in both modules',
  updater.includes('NotificationCompat.Builder') && zUpdater.includes('NotificationCompat.Builder') &&
  zManifest.includes('android.permission.POST_NOTIFICATIONS') &&
  main.includes('Ειδοποιήσεις αναβάθμισης'));
const zStyles=read('android/zelda/src/main/res/values/styles.xml');
const zStyles31=read('android/zelda/src/main/res/values-v31/styles.xml');
check('no black splash, branded cover until first paint', !zStyles.includes('@android:color/black') && zStyles.includes('@color/zelda_background') && zStyles31.includes('windowSplashScreenBackground') && zWeb.includes('ZELDA\\nTRAVELER') && zWeb.includes('onPageCommitVisible') && !zWeb.includes('progress.visibility = View.VISIBLE'));

console.log(passed + ' android contract tests passed');
