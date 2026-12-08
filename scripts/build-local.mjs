import fs from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
const root=path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const config=JSON.parse(await fs.readFile(path.join(root,'toolchain.local.json'),'utf8'));
const args=process.argv.slice(2);
if(args.some(a=>/connected|install|uninstall|device|managedDevice/i.test(a))) throw Error('Device tasks are disabled.');
const online=args.includes('--online');
const tasks=args.filter(a=>a!=='--online');
const javaHome=path.normalize(config.javaHome);
const home=config.buildUserHome || path.join(root,'.build-home');
const buildRoot=config.buildProjectDir || root;
const sourcePaths=['settings.gradle.kts','build.gradle.kts','gradle.properties','local.properties','gradlew','gradlew.bat','app/build.gradle.kts','app/src','app/schemas','gradle/wrapper'];
const sourceFiles=[];
async function walk(p) {
    if((await fs.stat(p)).isFile()) { sourceFiles.push(path.relative(root,p)); return; }
    for(const item of await fs.readdir(p)) await walk(path.join(p,item));
}
for(const rel of sourcePaths) { try { await walk(path.join(root,rel)); } catch(e) { if(e.code!=='ENOENT')throw e; } }
const snapshot=[];
if(path.resolve(buildRoot)!==path.resolve(root)) {
    await fs.mkdir(buildRoot,{recursive:true});
    const marker=path.join(buildRoot,'.dailyflow-build-owner.json');
    let owner;
    try { owner=JSON.parse(await fs.readFile(marker,'utf8')); } catch(e) { if(e.code!=='ENOENT') throw e; }
    if(!owner || path.resolve(owner.sourceRoot)!==path.resolve(root)) throw Error('Build mirror must already be assigned to this source project.');
    for(const stale of owner.files || []) {
        if(sourceFiles.includes(stale)) continue;
        const target=path.resolve(buildRoot,stale);
        if(!target.startsWith(path.resolve(buildRoot)+path.sep))throw Error('Unsafe stale mirror path');
        await fs.unlink(target).catch(e=>{if(e.code!=='ENOENT')throw e;});
    }
    for(const rel of sourceFiles) {
        const destination=path.resolve(buildRoot,rel);
        if(!destination.startsWith(path.resolve(buildRoot)+path.sep))throw Error('Unsafe source path');
        await fs.mkdir(path.dirname(destination),{recursive:true});
        await fs.copyFile(path.join(root,rel),destination);
        const hash=createHash('sha256').update(await fs.readFile(path.join(root,rel))).digest('hex');
        if(hash!==createHash('sha256').update(await fs.readFile(destination)).digest('hex'))throw Error('Source mismatch: '+rel);
        snapshot.push({path:rel,sha256:hash});
    }
    await fs.writeFile(marker,JSON.stringify({sourceRoot:root,files:sourceFiles},null,2));
}
await fs.mkdir(home,{recursive:true});
const env={...process.env,JAVA_HOME:javaHome,ANDROID_HOME:config.androidSdk,ANDROID_SDK_ROOT:config.androidSdk,ANDROID_USER_HOME:path.join(home,'.android'),GRADLE_USER_HOME:config.gradleUserHome || path.join(root,'.gradle-user-home')};
delete env.ANDROID_SDK_HOME; delete env.ANDROID_PREFS_ROOT;
if(config.readOnlyGradleCache)env.GRADLE_RO_DEP_CACHE=config.readOnlyGradleCache;
const gradleArgs=['-Duser.home='+home,'-cp',config.gradleLauncherJar,'org.gradle.launcher.GradleMain','--no-daemon','--console=plain',...(online?[]:['--offline']),...(tasks.length?tasks:[':app:testDebugUnitTest',':app:assembleDebug'])];
const stamp=new Date().toISOString().replace(/[:.]/g,'-');
const evidence=path.join(root,'docs/evidence/phase2');
await fs.mkdir(evidence,{recursive:true});
await fs.writeFile(path.join(evidence,'source-snapshot.json'),JSON.stringify({at:new Date().toISOString(),buildProject:buildRoot,files:snapshot},null,2));
const chunks=[];
const child=spawn(path.join(javaHome,'bin/java.exe'),gradleArgs,{cwd:buildRoot,env,stdio:['ignore','pipe','pipe'],windowsHide:true});
child.stdout.on('data',b=>{chunks.push(b);process.stdout.write(b);});
child.stderr.on('data',b=>{chunks.push(b);process.stderr.write(b);});
child.on('error',e=>{console.error(e);process.exitCode=1;});
child.on('close',async code=>{
    await fs.writeFile(path.join(evidence,'build-local-'+stamp+'.log'),Buffer.concat(chunks));
    await fs.writeFile(path.join(evidence,'build-local-'+stamp+'.json'),JSON.stringify({at:new Date().toISOString(),exitCode:code,buildProject:buildRoot,args:gradleArgs},null,2));
    if(buildRoot!==root) {
        for(const rel of ['app/schemas','app/build/outputs/apk/debug','app/build/test-results/testDebugUnitTest','app/build/reports/tests/testDebugUnitTest','app/build/reports/lint-results-debug.html','app/build/reports/lint-results-debug.xml','app/build/reports/lint-results-debug.txt','app/build/host-renders']) {
            const source=path.join(buildRoot,rel);
            if(await fs.stat(source).catch(()=>null)) await fs.cp(source,path.join(root,rel),{recursive:true});
        }
    }
    process.exitCode=code??1;
});
