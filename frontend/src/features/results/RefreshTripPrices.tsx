import type { SavedTrip } from '../profile/api';
import { refreshTripPrices } from './api';
import { SearchActionButton } from './SearchActionButton';

export function RefreshTripPrices({ trip }: { trip: SavedTrip }) {
  return <div className="profile-price-refresh">
    <p>Кнопка запустит новый подбор. Сохранённая цена останется прежней.</p>
    <SearchActionButton
      label="Обновить цены"
      retryLabel="Повторить обновление цен"
      previousSearchId={trip.sourceSearchId}
      execute={(key, signal) => refreshTripPrices(trip, key, signal)}
    />
  </div>;
}
