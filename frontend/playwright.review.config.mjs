import {defineConfig} from '@playwright/test';

export default defineConfig({
 testDir:'./tests/browser',
 testMatch:['review-readonly-status.spec.js','review-task-metadata.spec.js'],
 workers:1,
 timeout:60000,
 use:{headless:true},
 outputDir:'./test-results/review/artifacts',
 reporter:[['list'],['json',{outputFile:'./test-results/review/results.json'}]],
});
