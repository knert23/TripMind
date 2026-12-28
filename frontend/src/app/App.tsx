import { Link, NavLink, Route, Routes, useLocation } from 'react-router';
import { useEffect } from 'react';
import { Planner } from '../pages/Planner';
import { Results } from '../pages/Results';
import { Walk } from '../pages/Walk';
import { Auth } from '../pages/Auth';
import { Profile } from '../pages/Profile';
import { NotFound } from '../pages/NotFound';
import { SessionProvider, useSession } from '../features/auth/session';
import { CityCatalogProvider } from '../features/planner/cityCatalog';

export function App() {
  return <SessionProvider><CityCatalogProvider><Site /></CityCatalogProvider></SessionProvider>;
}

function Site() {
  const location = useLocation();
  const { pathname } = location;
  const { session } = useSession();
  const returnTo = /^\/(?:results|walk)(?:\/|$)/.test(pathname)
    ? pathname + location.search + location.hash : undefined;
  useEffect(() => { window.scrollTo(0, 0); }, [pathname]);
  return <>
    <a className="skip-link" href="#main">К содержанию</a>
    <header className="site-header">
      <div className="shell site-bar">
        <Link className="logo" to="/" aria-label="TripMind, к планированию">
          <svg viewBox="0 0 46 42" aria-hidden="true">
            <path d="M3 17 42 3 30 39 20 27 11 32 13 22Z" fill="#f77943" stroke="#f77943" strokeWidth="3" strokeLinejoin="round"/>
            <path d="M11 32 16 20 42 3 21 25Z" fill="#b64926"/>
            <path d="M3 17 42 3 16 20 11 32 12 22Z" fill="#ff9b60"/>
            <path d="M11 32 15 21 42 3 20 24 11 32Z" fill="#fff"/>
            <path d="M11 32 20 24 22 29Z" fill="#c64b20"/>
          </svg>
          TripMind
        </Link>
        <nav aria-label="Главное меню">
          <NavLink to="/" className="plan-link" end>Планирование</NavLink>
          {session.status === 'member'
            ? <NavLink to="/profile">Профиль</NavLink>
            : <NavLink to="/login" state={returnTo ? { returnTo } : undefined}>Войти</NavLink>}
        </nav>
      </div>
    </header>
    <main className="shell" id="main">
      <Routes>
        <Route path="/" element={<Planner />} />
        <Route path="/results/:searchId?" element={<Results />} />
        <Route path="/walk/:searchId?/:optionId?" element={<Walk />} />
        <Route path="/login" element={<Auth />} />
        <Route path="/profile" element={<Profile />} />
        <Route path="*" element={<NotFound />} />
      </Routes>
    </main>
  </>;
}
