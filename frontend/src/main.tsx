import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { BrowserRouter, Route, Routes } from 'react-router-dom'
import { MerchantApp } from './merchant'
import { AccountCenter } from './account-center'
import { RecoverAccount, Registration, SecureLogin } from './account-flow'
import { PublicCheckout } from './public-payment'
import { RouteFocus } from './ui'
import './style.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <BrowserRouter>
      <a href="#main" className="skip-link" onClick={event => {
        event.preventDefault()
        document.getElementById('main')?.focus()
      }}>Ir al contenido</a>
      <RouteFocus />
      <Routes>
        <Route path="/p" element={<PublicCheckout />} />
        <Route path="/registro" element={<Registration />} />
        <Route path="/acceso-seguro" element={<SecureLogin />} />
        <Route path="/recuperar" element={<RecoverAccount />} />
        <Route path="/cuenta" element={<AccountCenter />} />
        <Route path="/*" element={<MerchantApp />} />
      </Routes>
    </BrowserRouter>
  </StrictMode>,
)
