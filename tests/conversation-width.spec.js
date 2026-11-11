import {test,expect} from '@playwright/test';
import {readFileSync} from 'node:fs';
const css=['frontend/src/styles.css','frontend/src/product-theme.css','frontend/src/conversation-page.css'].map(p=>readFileSync(p,'utf8')).join('\n');
for(const width of [1600,900,390])test(`Doubao-style page centers transcript and contains long evidence at ${width}px`,async({page})=>{
 await page.setViewportSize({width,height:900});
 await page.setContent(`<style>${css}</style><div class="conversation-page"><aside class="sidebar"></aside><main class="conversation-main main-workspace"><header class="topbar"></header><div class="conversation-thread"><div class="conversation-scroll"><div class="conversation-viewport"><div class="conversation-transcript"><div class="messages"><article class="assistant-message"><div class="assistant-content"><pre class="email-body">${'https://example.test/'+ 'a'.repeat(500)}</pre></div></article></div></div></div></div><div class="composer-area"><div class="composer"><textarea>Input</textarea></div></div></div></main></div>`);
 const m=await page.locator('.messages').boundingBox(),c=await page.locator('.composer').boundingBox();
 expect(Math.abs(m.width-c.width)).toBeLessThan(20);
 if(width===1600){expect(m.width).toBeGreaterThan(950);expect(m.width).toBeLessThanOrEqual(1000);}
 if(width===390)expect(m.width).toBeGreaterThan(330);
 expect(await page.locator('.conversation-viewport').evaluate(e=>e.scrollWidth<=e.clientWidth)).toBe(true);
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBe(true);
});
