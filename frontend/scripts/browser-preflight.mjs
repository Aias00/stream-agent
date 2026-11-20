import fs from 'node:fs';import path from 'node:path';import {chromium} from '@playwright/test';
const root=path.resolve(import.meta.dirname,'..'),deps=path.join(root,'node_modules');
if(fs.lstatSync(deps).isSymbolicLink()||fs.realpathSync(deps)!==deps)throw Error('Browser dependencies must be the private frontend installation');
const manifest=JSON.parse(fs.readFileSync(path.join(deps,'@playwright/test/package.json')));
if(manifest.version!=='1.64.1')throw Error('Playwright version drift');
const browser=await chromium.launch();const page=await browser.newPage();await page.setContent('<button aria-label="preflight">ready</button>');await page.getByRole('button',{name:'preflight'}).click();console.log(JSON.stringify({privateDependencies:deps,playwright:manifest.version,browser:browser.version(),platform:process.platform,passed:true}));await browser.close();
