import React from 'react'
import ReactDOM from 'react-dom/client'
import App from './App.tsx'
import './index.css'
import { installJcefHostRepaintCoordinator } from './utils/jcefHostRepaint.ts'
import { ACPBridge } from './utils/bridge.ts'
import { browserBasePath } from './utils/chatLinks.ts'
import { installLinkClickHandler } from './utils/linkClicks.ts'
import { UiOwnerGate } from './components/UiOwnerGate.tsx'
import { BrowserBaseUrlProvider } from './components/ChatLink.tsx'

installJcefHostRepaintCoordinator()
installLinkClickHandler()
ACPBridge.initialize()
if (!browserBasePath()) ACPBridge.readBrowserAddress()

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <UiOwnerGate>
      <BrowserBaseUrlProvider>
        <App />
      </BrowserBaseUrlProvider>
    </UiOwnerGate>
  </React.StrictMode>,
)
