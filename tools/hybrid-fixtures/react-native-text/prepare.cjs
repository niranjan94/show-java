const { cpSync, copyFileSync, mkdirSync, readFileSync, writeFileSync } = require("node:fs");
const { dirname, join } = require("node:path");

const root = __dirname;
const app = join(root, "app");
const template = join(dirname(require.resolve("@react-native-community/template/package.json")), "template");
mkdirSync(app);
cpSync(join(template, "android"), join(app, "android"), { recursive: true });

for (const file of ["index.js", "app.json", "babel.config.js", "metro.config.js"]) {
  copyFileSync(join(template, file), join(app, file));
}
for (const [from, to] of [
  ["App.tsx", "App.tsx"],
  ["app.package.json", "package.json"],
  ["app.pnpm-lock.yaml", "pnpm-lock.yaml"],
  ["app.pnpm-workspace.yaml", "pnpm-workspace.yaml"],
]) {
  copyFileSync(join(root, from), join(app, to));
}

const properties = join(app, "android", "gradle.properties");
writeFileSync(properties, readFileSync(properties, "utf8").replace("hermesEnabled=true", "hermesEnabled=false"));
const gradle = join(app, "android", "app", "build.gradle");
writeFileSync(gradle, readFileSync(gradle, "utf8")
  .replace("2026004.+'", "2026004.0.1'")
  .replace('applicationId "com.helloworld"', 'applicationId "com.njlabs.fixture.reactnativetext"'));
const metro = join(app, "metro.config.js");
writeFileSync(metro, readFileSync(metro, "utf8").replace("const config = {};", `const config = {
  maxWorkers: 2,
  resolver: { useWatchman: false },
};`));
