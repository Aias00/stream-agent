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
export async function adminSettings(page, selector) {
  const menu=page.locator('details.admin-settings-nav');
  if(!await menu.evaluate(element=>element.open))await menu.locator('summary').click();
  await page.locator(selector).click();
}

export async function selectAdminTenant(page, tenant) {
  const current=page.getByText('当前空间：'+tenant,{exact:true}),choice=page.getByRole('button',{name:new RegExp(tenant)});
  await expect(current.or(choice)).toBeVisible();
  if(!await current.isVisible()){await choice.click();await expect(choice).toHaveAttribute('aria-pressed','true');}
}
