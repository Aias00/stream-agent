import {defineConfig} from '@playwright/test';
export default defineConfig({testDir:'./tests',workers:1,timeout:60000,use:{headless:true},reporter:'list',globalSetup:'./scripts/browser-artifact.mjs'});
