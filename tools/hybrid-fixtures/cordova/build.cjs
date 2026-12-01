const { resolve } = require("node:path");
const CordovaAndroid = require("cordova-android");
const { createRequire } = require("node:module");
const { ConfigParser } = createRequire(require.resolve("cordova-android"))("cordova-common");

async function build() {
  const root = __dirname;
  const config = new ConfigParser(resolve(root, "config.xml"));
  const destination = resolve(root, "android");
  await CordovaAndroid.createPlatform(destination, config, {});
  const platform = new CordovaAndroid("android", destination);
  await platform.prepare({
    root,
    locations: { rootConfigXml: config.path, www: resolve(root, "www") },
    projectConfig: config,
  });
  await platform.build({ release: true, argv: ["--packageType=apk", "--gradleArg=--max-workers=2 --no-daemon"] });
}

build().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
