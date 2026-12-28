import { Link } from 'react-router';

export function NotFound() {
  return <div className="page">
    <h1>Страница не найдена</h1>
    <p className="subtitle">Возможно, адрес устарел.</p>
    <Link className="button secondary" to="/">К планированию</Link>
  </div>;
}
