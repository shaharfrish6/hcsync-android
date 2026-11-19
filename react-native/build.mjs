// Node 22.13+; no build dependencies. Keep the shipped JS in sync with the RN source.
import { readFileSync, writeFileSync } from 'node:fs';
import { stripTypeScriptTypes } from 'node:module';
let source = stripTypeScriptTypes(readFileSync(new URL('hcsync-react-native.ts', import.meta.url), 'utf8'));
source = source.replace('import AsyncStorage from "@react-native-async-storage/async-storage";', 'const storage = require("@react-native-async-storage/async-storage"); const AsyncStorage = storage.default || storage;')
  .replace(/import \{(.*?)\} from "react-native-health-connect";/, 'const {$1} = require("react-native-health-connect");')
  .replace(/export /g, '');
source += '\nmodule.exports = { connectHealth, syncHealth, syncHealthOnce, resetHealthSync };\n';
writeFileSync(new URL('hcsync-react-native.js', import.meta.url), source);
