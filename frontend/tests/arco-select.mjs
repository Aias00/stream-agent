import {expect} from '@playwright/test';
/** Operate the real Arco listbox using its preserved semantic option values. */
export async function choose(locator,value){
 const field=locator.filter({visible:true});await field.click();
 await expect(field).toHaveAttribute('aria-expanded','true');const popup=field.page().locator('#'+await field.getAttribute('aria-controls'));await expect(popup).toBeVisible();
 const option=popup.getByRole('option').and(popup.locator('[data-value='+JSON.stringify(String(value))+']'));
 await option.click();await expect(field).toHaveAttribute('data-value',String(value));await expect(field).toHaveAttribute('aria-expanded','false');await expect(popup).toBeHidden();
}
export async function options(locator){
 const field=locator.filter({visible:true});await field.click();const list=field.page().locator('#'+await field.getAttribute('aria-controls'));await expect(list).toBeVisible();const result=await list.getByRole('option').evaluateAll(nodes=>nodes.map(node=>({value:node.dataset.value,text:node.textContent,disabled:node.getAttribute('aria-disabled')==='true'})));await field.press('Escape');await expect(list).toBeHidden();return result;
}
export async function setChecked(input,checked){
 const control=input.filter({visible:true});
 // The pinned official Pro CSS intentionally hides the native checkbox box.
 // Click Arco's visible label, then assert the actual native checked state.
  const actual=await input.isChecked();if(actual!==checked){if(await input.evaluate(node=>node.tagName==='BUTTON'))await input.click();else await input.locator('xpath=ancestor::label[contains(@class,"arco-checkbox") or contains(@class,"arco-radio")][1]').click();}
 await expect(input).toBeChecked({checked});
}
