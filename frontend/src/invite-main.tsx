import {createRoot} from 'react-dom/client';
import {AppProviders} from './AppProviders';
import Invitation from './Invitation';
createRoot(document.getElementById('root')!).render(<AppProviders><Invitation/></AppProviders>);
