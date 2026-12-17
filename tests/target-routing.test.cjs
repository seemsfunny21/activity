const fs = require('fs');
const main = fs.readFileSync('android/app/src/main/java/gr/seemsfunny/activitybridge/MainActivity.kt', 'utf8');
const cloud = fs.readFileSync('android/app/src/main/java/gr/seemsfunny/activitybridge/ActivityCloud.kt', 'utf8');
const manifest = fs.readFileSync('android/app/src/main/AndroidManifest.xml', 'utf8');
const web = fs.readFileSync('android/app/src/main/java/gr/seemsfunny/activitybridge/WebAppActivity.kt', 'utf8');
const checks = [
  ['Activity home selections trigger target-specific sync', main.includes('syncRequestedTarget(WebAppActivity.APP_VOLTES)') && main.includes('syncRequestedTarget(WebAppActivity.APP_ZELDA)')],
  ['External steps deep link dispatches the selected module', /uri\.host == "steps"[\s\S]*?target == "zelda" \|\| target == "voltes"[\s\S]*?syncRequestedTarget\(target\)/.test(main)],
  ['Zelda and Voltes use separate local credentials', main.includes('ActivityCloud.hasZeldaDeviceToken(this)') && main.includes('ActivityCloud.hasToken(this)')],
  ['Zelda and Voltes use separate sync methods', main.includes('ActivityCloud.syncZeldaDailySteps(this@MainActivity, hc, 7)') && main.includes('ActivityCloud.syncDailySteps(this@MainActivity, hc, 7)')],
  ['Pairing immediately syncs the paired destination', main.includes('syncRequestedTarget("zelda")') && main.includes('syncRequestedTarget("voltes")')],
  ['Target navigation opens the selected WebView before optional Health Connect sync', (() => {
    const start = main.indexOf('private fun syncRequestedTarget(target: String, openApp: Boolean = true)');
    const end = main.indexOf('private fun syncVoltesSteps()', start);
    const route = main.slice(start, end);
    return start >= 0 && end > start &&
      route.indexOf('if (openApp) openWebApp(target)') >= 0 &&
      route.indexOf('if (openApp) openWebApp(target)') < route.indexOf('if (cloudSyncBusy)') &&
      route.indexOf('if (openApp) openWebApp(target)') < route.indexOf('val hc = client') &&
      route.indexOf('if (openApp) openWebApp(target)') < route.indexOf('lifecycleScope.launch');
  })()],
  ['Activity manifest receives steps deep links', manifest.includes('android:host="steps"')],
  ['Activity manifest registers the embedded WebView screen', manifest.includes('android:name=".WebAppActivity"')],
  ['Zelda sync uses zelda-account, not Voltes activity-sync', /syncZeldaDailySteps[\s\S]*?request\("zelda-account"/.test(cloud)],
  ['Voltes sync remains on activity-sync', /syncDailySteps[\s\S]*?request\("activity-sync"/.test(cloud)],
  ['WebView contains both standalone web applications', web.includes('https://seemsfunny21.github.io/voltes/') && web.includes('https://seemsfunny21.github.io/zeldatraveler/')]
];
let failed = 0;
for (const [name, ok] of checks) { console.log((ok ? 'PASS ' : 'FAIL ') + name); if (!ok) failed++; }
if (failed) process.exit(1);
console.log(checks.length + ' Activity routing checks passed.');
