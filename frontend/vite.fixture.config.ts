import {defineConfig,mergeConfig} from 'vite';
import {fileURLToPath,URL} from 'node:url';
import production from './vite.config.ts';
export default mergeConfig(production,defineConfig({build:{outDir:'dist-fixture',rollupOptions:{input:{fixture:fileURLToPath(new URL('fixture-main.html',import.meta.url)),surfaces:fileURLToPath(new URL('fixture-surfaces.html',import.meta.url)),recovery:fileURLToPath(new URL('fixture-recovery.html',import.meta.url))}}}}));
