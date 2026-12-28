import istanbul from '../../prototype/assets/istanbul.svg';
import { TripPlannerForm } from '../features/planner/TripPlannerForm';

export function Planner() {
  return <>
    <section className="hero" aria-labelledby="planner-title">
      <div>
        <h1 id="planner-title">Куда поедем<span>?</span></h1>
        <p>Опишите поездку своими словами. Подберём перелёт, жильё и маршрут для прогулок.</p>
      </div>
      <img src={istanbul} alt="" width="620" height="300" />
    </section>
    <TripPlannerForm />
  </>;
}
