import { api } from './http';

export interface DemoFlight {
  number: string;
  from: string;
  to: string;
  departure: string;
  arrival: string;
}

export interface DemoOption {
  id: string;
  title: string;
  outbound: DemoFlight;
  inbound: DemoFlight;
  stay: { type: 'hotel' | 'apartment'; name: string; source: string; rating?: string };
  price: { roundTrip: number; stay: number; currency: string; total: number };
}

export interface DemoOptions {
  checkedOn: string;
  checkIn: string;
  checkOut: string;
  adults: number;
  options: DemoOption[];
}

export function loadDemoOptions(signal?: AbortSignal) {
  return api.request<DemoOptions>('/demo/options', { signal });
}
