// Resolve react-native-device-link from ../src so library edits show up without a rebuild,
// and make sure only the example's copy of react / react-native is used.
const { getDefaultConfig } = require('expo/metro-config');
const fs = require('fs');
const path = require('path');

const root = path.resolve(__dirname, '..');
const config = getDefaultConfig(__dirname);

config.watchFolders = [root];
config.resolver.nodeModulesPaths = [path.resolve(__dirname, 'node_modules'), path.resolve(root, 'node_modules')];
// Only the example's own copies of these packages may be bundled. Anything else (the
// root node_modules, or the main checkout's when node_modules is a symlink, as in git
// worktrees) would give the bundle two React Natives and the app would not start.
const singletons = ['react', 'react-native', 'expo', 'expo-modules-core'];
const exampleModules = [path.resolve(__dirname, 'node_modules')];
try {
  const real = fs.realpathSync(exampleModules[0]);
  if (real !== exampleModules[0]) exampleModules.push(real);
} catch {}
const escape = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
config.resolver.blockList = [
  ...[].concat(config.resolver.blockList ?? []),
  new RegExp(
    `^(?!(?:${exampleModules.map(escape).join('|')})/).*/node_modules/(?:${singletons.map(escape).join('|')})/.*`,
  ),
];

const defaultResolve = config.resolver.resolveRequest;
config.resolver.resolveRequest = (context, moduleName, platform) => {
  if (moduleName === 'react-native-device-link') {
    return { type: 'sourceFile', filePath: path.resolve(root, 'src/index.ts') };
  }
  return (defaultResolve ?? context.resolveRequest)(context, moduleName, platform);
};

module.exports = config;
