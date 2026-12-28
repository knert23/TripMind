import { useState } from 'react';
import { localDate } from '../results/format';
import type { Geometry, Position, WalkData, WalkStop } from './api';
import './walk.css';

const view = { width: 560, height: 340, margin: 29 };
const kilometres = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2, minimumFractionDigits: 2 });
const celsius = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 1, signDisplay: 'exceptZero' });

function isPosition(value: unknown): value is Position {
  return Array.isArray(value) && value.length === 2 && value.every(Number.isFinite) &&
    Math.abs(value[0]) <= 180 && Math.abs(value[1]) <= 90;
}

function lines(geometry: Geometry | undefined): Position[][] {
  if (!geometry || !Array.isArray(geometry.coordinates)) return [];
  const candidates = geometry.type === 'LineString' ? [geometry.coordinates]
    : geometry.type === 'MultiLineString' ? geometry.coordinates : [];
  return candidates.filter(line => Array.isArray(line) && line.length >= 2 && line.every(isPosition));
}

export function ProjectedMap({ stops, geometry, active, select }: {
  stops: WalkStop[]; geometry?: Geometry; active?: number;
  select: (index: number) => void;
}) {
  const drawable = stops.filter(stop => isPosition(stop.position));
  const routeLines = lines(geometry);
  const points = [...routeLines.flat(), ...drawable.map(stop => stop.position)];
  if (!points.length) return null;

  const longitudeReference = points[0][0];
  const latitudeMean = points.reduce((sum, point) => sum + point[1], 0) / points.length;
  const latitudeFactor = Math.max(.01, Math.cos(latitudeMean * Math.PI / 180));
  const dx = (lon: number) => (((lon - longitudeReference + 540) % 360) - 180) * latitudeFactor;
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
  for (const point of points) {
    const x = dx(point[0]);
    minX = Math.min(minX, x); maxX = Math.max(maxX, x);
    minY = Math.min(minY, point[1]); maxY = Math.max(maxY, point[1]);
  }
  const scale = Math.min((view.width - 2 * view.margin) / Math.max(maxX - minX, .00008),
    (view.height - 2 * view.margin) / Math.max(maxY - minY, .00008));
  const project = ([lon, lat]: Position): Position => [
    view.width / 2 + (dx(lon) - (minX + maxX) / 2) * scale,
    view.height / 2 - (lat - (minY + maxY) / 2) * scale,
  ];

  return <figure className="walk-plan">
    <svg role="img" aria-label="Схема прогулки с пронумерованными остановками"
      viewBox={'0 0 ' + view.width + ' ' + view.height}>
      <rect x="0" y="0" width={view.width} height={view.height} rx="14" className="walk-plan-background" />
      {routeLines.map((line, index) => <polyline key={index} data-testid="walk-route-segment"
        points={line.map(point => project(point).map(v => v.toFixed(2)).join(',')).join(' ')}
        className="walk-route-line" />)}
      {drawable.map(stop => {
        const [x, y] = project(stop.position);
        return <g key={stop.placeId} transform={'translate(' + x.toFixed(2) + ' ' + y.toFixed(2) + ')'}
          className={'walk-stop-marker' + (stop.index === active ? ' walk-stop-marker-current' : '')}
          data-testid="walk-map-marker" data-stop-index={stop.index}
          onClick={() => select(stop.index)}>
          <title>{stop.index}. {stop.name}</title>
          <circle r="13" />
          <text textAnchor="middle" dominantBaseline="central">{stop.index}</text>
        </g>;
      })}
    </svg>
    <figcaption>Схема без подложки. Данные мест и маршрута:
      {' '}<a href="https://www.geoapify.com/">Geoapify</a>,
      {' '}<a href="https://www.openstreetmap.org/copyright">© участники OpenStreetMap</a>.
    </figcaption>
  </figure>;
}

export function WalkView({ value }: { value: WalkData }) {
  const [active, select] = useState<number>();
  const stops = [...value.stops].sort((a, b) => a.index - b.index);
  const weather = [...value.weather].sort((left, right) => left.date.localeCompare(right.date));
  return <div className="walk-view">
    <p className="subtitle">Пешеходная прогулка по выбранному городу.</p>
    {(typeof value.distanceMeters === 'number' || typeof value.walkingSeconds === 'number') &&
      <p className="walk-metrics" aria-label="Длина и время пешком">
        {typeof value.distanceMeters === 'number' && <strong>{kilometres.format(value.distanceMeters / 1000)} км</strong>}
        {typeof value.walkingSeconds === 'number' && <strong>{Math.round(value.walkingSeconds / 60)} минут пешком</strong>}
        <span>Без осмотра и дороги от жилья.</span>
      </p>}
    {value.warnings.length > 0 && <ul className="walk-warnings" aria-label="Предупреждения">
      {value.warnings.map((item, index) => <li key={item.code + index}>{item.message}</li>)}
    </ul>}
    <ProjectedMap stops={stops} geometry={value.geometry} active={active} select={select} />
    <section aria-labelledby="walk-stops-title">
      <h2 id="walk-stops-title">Остановки</h2>
      {stops.length > 0
        ? <ol className="walk-stops" aria-label="Остановки по порядку">{stops.map(stop =>
          <li key={stop.placeId} data-stop-index={stop.index}>
            <button type="button" className="walk-stop-button" aria-pressed={active === stop.index}
              onClick={() => select(stop.index)}>
              <span className="walk-stop-number">{stop.index}</span>
              <span><strong>{stop.name}</strong>{stop.description && <small>{stop.description}</small>}</span>
            </button>
          </li>)}</ol>
        : <p>Для этого варианта остановок пока нет.</p>}
    </section>
    <section aria-labelledby="walk-weather-title">
      <h2 id="walk-weather-title">Погода</h2>
      {weather.length > 0 ? <>
        <ul className="walk-weather-list" aria-label="Доступные дни прогноза">
          {weather.map(day => <li key={day.date}>
            <time dateTime={day.date}>{localDate(day.date)}</time>{' · '}
            {celsius.format(day.minCelsius)}…{celsius.format(day.maxCelsius)} °C
            {typeof day.precipitationProbability === 'number' && ' · Осадки: ' + day.precipitationProbability + '%'}
            {day.description && ' · ' + day.description}
          </li>)}
        </ul>
        <p className="note">Прогноз: <a href="https://open-meteo.com/">Open-Meteo</a>.</p>
      </> : <p>На даты поездки прогноза пока нет.</p>}
    </section>
  </div>;
}
