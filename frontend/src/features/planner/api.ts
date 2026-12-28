import { api } from '../../shared/api/http';

export type StayType = 'HOTEL' | 'APARTMENT';
export type CityRole = 'ORIGIN' | 'DESTINATION';

export type RecommendationStatus =
  | 'GEO_TIMEOUT' | 'GEO_UNAVAILABLE' | 'GEO_NO_MATCH' | 'GEO_AMBIGUOUS' | 'GEO_INVALID'
  | 'GEO_COUNTRY_MISMATCH' | 'INVALID_HINT'
  | 'SEARCH_TIMEOUT' | 'SEARCH_UNAVAILABLE' | 'SEARCH_RATE_LIMIT' | 'SEARCH_MISMATCH' | 'REGISTRY_REJECTED';

/** Server-owned display state; do not include in manually submitted parameters. */
export interface PendingRecommendation {
  city: string;
  reason: string;
  countryCode: string;
  status: RecommendationStatus;
  attempts: number;
  retryable: boolean;
}

export interface CriteriaDraft {
  // Server-recognized seasonal intent; exact dates remain unset until user clarifies.
  periodHint?: 'NEW_YEAR';
  pendingRecommendation?: PendingRecommendation;
  durationNights?: number;
  originText?: string;
  destinationText?: string;
  originCityId?: string;
  destinationCityId?: string;
  outboundDate?: string;
  returnDate?: string;
  adults?: number;
  budget?: { amount: number; currency: string };
  stayTypes?: StayType[];
  interests?: string[];
}

export interface TripCriteria {
  originCityId: string;
  destinationCityId: string;
  outboundDate: string;
  returnDate: string;
  adults: number;
  budget: { amount: number; currency: string };
  stayTypes: StayType[];
  interests?: string[];
}

export interface OptionReference {
  searchId: string;
  optionId: string;
}

export interface ConversationMessage {
  tools?: import('./AgentTools').ToolResults;
  id: string;
  sequence: number;
  role: 'USER' | 'ASSISTANT';
  text: string;
  createdAt: string;
  searchId?: string;
  selectedOption?: OptionReference;
}

export interface SearchProposal {
  criteria: TripCriteria;
  replan?: {
    baseOption: OptionReference;
    keepStay: boolean;
    replace: 'INBOUND_FLIGHT';
    inboundDepartureWindow: 'MORNING' | 'AFTERNOON' | 'EVENING' | 'NIGHT';
  };
}

export interface PlannerResponse {
  action: 'CLARIFY' | 'CHANGE_CRITERIA' | 'PROPOSE_SEARCH' | 'COMPARE' | 'PROPOSE_WALK' | 'REFUSE' | 'MANUAL_MODE';
  userMessage: ConversationMessage;
  assistantMessage: ConversationMessage;
  criteriaDraft?: CriteriaDraft;
  missingFields?: string[];
  conflictingFields?: string[];
  cityChoices?: Array<{
    role: CityRole;
    cities: Array<{ id: string; name: string; countryCode: string }>;
  }>;
  proposal?: SearchProposal;
}

export interface CityChoice {
  role: CityRole;
  cityId: string;
  assistantMessageId: string;
}

export interface PlannerRequest {
  text: string;
  form?: CriteriaDraft;
  cityChoice?: CityChoice;
  selectedOption?: OptionReference;
}

export function createConversation(signal?: AbortSignal) {
  return api.request<{ id: string }>('/conversations', { method: 'POST', signal });
}

export function postPlannerMessage(conversationId: string, body: PlannerRequest, idempotencyKey: string, signal?: AbortSignal) {
  return api.request<PlannerResponse>('/conversations/' + encodeURIComponent(conversationId) + '/messages', {
    method: 'POST', body, idempotencyKey, signal,
  });
}
