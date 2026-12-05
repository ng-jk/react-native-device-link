// Resolve react-native-device-link from ../src so library edits show up without a rebuild,
// and make sure only the example's copy of react / react-native is used.
const { getDefaultConfig } = require('expo/metro-config');
const path = require('path');

const root = path.resolve(__dirname, '..');
const config = getDefaultConfig(__dirname);

config.watchFolders = [root];
config.resolver.nodeModulesPaths = [path.resolve(__dirname, 'node_modules'), path.resolve(root, 'node_modules')];
config.resolver.blockList = [
  ...[].concat(config.resolver.blockList ?? []),
  new RegExp(`${path.resolve(root, 'node_modules', 'react')}/.*`),
  new RegExp(`${path.resolve(root, 'node_modules', 'react-native')}/.*`),
  new RegExp(`${path.resolve(root, 'node_modules', 'expo')}/.*`),
  new RegExp(`${path.resolve(root, 'node_modules', 'expo-modules-core')}/.*`),
];

const defaultResolve = config.resolver.resolveRequest;
config.resolver.resolveRequest = (context, moduleName, platform) => {
  if (moduleName === 'react-native-device-link') {
    return { type: 'sourceFile', filePath: path.resolve(root, 'src/index.ts') };
  }
  return (defaultResolve ?? context.resolveRequest)(context, moduleName, platform);
};

module.exports = config;
