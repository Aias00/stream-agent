import {test,expect} from '@playwright/test';
import {startBuiltFixture} from '../../scripts/arco-fixture-server.mjs';
import {adminInventoryCases,openAdminInventory} from './unified-inventory-cases.js';
import {fixtureRoutes,capture,contained} from './unified-fixture.js';
let fixture;test.beforeAll(async()=>{fixture=await startBuiltFixture();});test.afterAll(async()=>fixture?.server.close());
for(const width of [1440,1366])for(const [id,section,title,action] of adminInventoryCases){
 test(`${id} ${title} ${width}`,async({page})=>{
 await page.setViewportSize({width,height:width===1366?768:900});const evidence=await fixtureRoutes(page,{populated:true});
 await page.goto(fixture.origin+'/admin/?section='+section);await expect(page.locator('.console-navbar')).toBeVisible();
 await openAdminInventory(page,action);for(const control of await page.getByRole('combobox').all())await expect(control).toHaveAccessibleName(/.+/);await expect(page.getByText(title,{exact:true}).first()).toBeVisible();
 await expect(page.locator('.console-navbar')).toHaveCSS('height','60px');await contained(page);await capture(page,`${id}-${width}-light`);
 // Each represented page is rendered under the actual official dark token switch.
 await page.getByRole('button',{name:'切换暗色模式',exact:true}).click();await expect(page.locator('body')).toHaveAttribute('arco-theme','dark');await expect(page.getByText(title,{exact:true}).first()).toBeVisible();await capture(page,`${id}-${width}-dark`);
 expect(evidence.errors).toEqual([]);expect(evidence.unhandled).toEqual([]);expect(evidence.writes).toEqual([]);
 });
}
