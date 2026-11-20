import {createChatController} from '/chat-controller.js';
/** Dialog code is fetched only when an authenticated operation needs a decision. */
export const createUiController=()=>createChatController({confirmAction:message=>import('./confirm-actions').then(m=>m.confirmAction(message))});
