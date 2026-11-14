import {expect} from "@playwright/test";

export async function accountAction(page, selector) {
  const menu=page.locator('details.account-menu');
  if(!await menu.isVisible())await page.getByRole('button',{name:'打开导航',exact:true}).click();
  if(!await menu.evaluate(element=>element.open))await menu.locator('summary').click();
  await page.locator(selector).click();
}

export async function selectAgent(page, agent) {
  const picker=page.locator('details.agent-picker');
  if(!await picker.evaluate(element=>element.open))await picker.locator('summary').click();
  await page.locator('#new-conversation-agent').selectOption(agent);
}
export async function openAdminMenu(page) {
  await page.locator('.semi-admin-header').waitFor({state:'visible'});
  const trigger = page.getByRole('button', {name:'菜单', exact:true});
  if (await trigger.isVisible() && await trigger.getAttribute('aria-expanded') !== 'true') await trigger.click();
}

export async function openAdminSettings(page) {
  await openAdminMenu(page);
  const settings = page.getByRole('menuitem', {name:'设置', exact:true});
  if (await settings.getAttribute('aria-expanded') !== 'true') await settings.click();
}

export async function adminNavigate(page, selector) {
  await openAdminMenu(page);
  if (/admin-nav-(organization|accounts|users|quota)$/.test(selector)) await openAdminSettings(page);
  await page.locator(selector).click();
  const trigger = page.getByRole('button', {name:'菜单', exact:true});
  if (await trigger.isVisible()) await expect(page.getByRole('dialog', {name:'管理菜单', exact:true})).toHaveCount(0);
}

export const adminSettings = adminNavigate;

export async function selectAdminTenant(page, tenant) {
  const current=page.getByText('当前空间：'+tenant,{exact:true}),choice=page.getByRole('button',{name:new RegExp(tenant)});
  await expect(current.or(choice)).toBeVisible();
  if(!await current.isVisible()){await choice.click();await expect(choice).toHaveAttribute('aria-pressed','true');}
}
