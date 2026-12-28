import { getAccessToken } from '../../auth/myHrSession';
import { navigationRegistry } from '../../services/navigation/navigationRegistry';
import { getRelevantNavigationActions } from './knowledgeBase';
import { sendMyHrChatMessage } from '../../api/myHrChatApi';
import { resolveWaviActions, waviPagePath, WAVI_PAGE_KEYS } from './waviActions';
import { chatErrorMessage } from './waviAnswerFormat';
import { WAVI_OUT_OF_SCOPE_REPLY } from './waviScope';

const staffRoles = ['COMPANY_ADMIN', 'HR'];
const isWorkplaceRole = (role) => [...staffRoles, 'EMPLOYEE'].includes(role);

// UI filtering supplements the existing protected routes and server authorization.
export function permittedActions(actions, role) {
  if (!isWorkplaceRole(role)) return actions.filter((action) => !action.path?.startsWith('/myhr/'));
  // The role's routes: the navigation registry's, plus every page the role has in Wavy's page table (Dashboard and
  // Delegated Access are real routes of those roles but are not search-palette entries, so they were dropped before).
  const permitted = [...navigationRegistry.getActions(role).map((action) => action.path.split('?')[0]),
    ...WAVI_PAGE_KEYS.map((key) => waviPagePath(key, role)).filter(Boolean)];
  return actions.filter((action) => {
    if (action.query && !action.path) return true;
    const path = action.path?.split('?')[0];
    return path && (permitted.includes(path) || path === '/myhr/change-password');
  });
}

const MAX_HISTORY_MESSAGES = 10;

/**
 * The earlier turns of THIS login session for the server, newest last. A turn keeps the opaque stamp the server issued
 * for it (the browser never interprets it); a turn with no stamp (a local workflow-guide reply) carries none, so the
 * server never treats it as verified. Failed attempts and notices are not conversation.
 */
export function serverHistory(history, sessionKey) {
  return (history || [])
    .filter((turn) => ['user', 'assistant'].includes(turn.sender) && typeof turn.text === 'string' && turn.text.trim()
      && !turn.error && typeof turn.provenance === 'string' && turn.provenance
      && (turn.sessionKey === undefined || turn.sessionKey === sessionKey))
    .slice(-MAX_HISTORY_MESSAGES)
    .map((turn) => ({ role: turn.sender, content: turn.text.slice(0, 4000),
      ...(typeof turn.provenance === 'string' && turn.provenance ? { provenance: turn.provenance } : {}) }));
}

/**
 * A failed authenticated chat request cannot be answered through a different data path. A 404 can mean the
 * feature is disabled, but cannot prove which authorization or verification decisions would have applied.
 */
export function chatFailureOutcome(error) {
  const status = error?.response?.status;
  const serverText = String(error?.response?.data?.message ?? '');
  if (status === 404) return { eligible: false, text: 'Wavy chat is not enabled for this workspace.', retry: false };
  if (status === 503 && /usage limit/i.test(serverText)) return { eligible: false, text: 'Wavy has reached its AI usage limit for now, so it cannot answer this question. Please try again later or contact your administrator.', retry: false };
  const { text, retry } = chatErrorMessage(error);
  return { eligible: false, text, retry };
}

export async function askWavi(query, options) {
  if (getAccessToken() && isWorkplaceRole(options.role)) {
    try {
      const reply = await sendMyHrChatMessage(query.slice(0, 2000), serverHistory(options.history, options.sessionKey));
      if (reply != null && (typeof reply !== 'object' || Array.isArray(reply))) return {
        text: "The assistant's response couldn't be displayed. Please try again.", error: true, mode: 'limited', actions: [],
      };
      if (reply?.message == null || (typeof reply.message === 'string' && !reply.message.trim())) return {
        text: 'The assistant returned an empty response. Please try again.', error: true, mode: 'limited', actions: [],
      };
      if (typeof reply.message !== 'string') return {
        text: "The assistant's response couldn't be displayed. Please try again.", error: true, mode: 'limited', actions: [],
      };
      const citations = (Array.isArray(reply.citations) ? reply.citations : [])
        .filter((citation) => Number.isInteger(citation?.sourceNumber) && citation.sourceNumber > 0 && citation.sourceNumber <= 99
          && typeof citation?.title === 'string')
        .slice(0, 10)
        .map((citation) => ({ sourceNumber: citation.sourceNumber, title: citation.title,
          documentName: typeof citation.documentName === 'string' ? citation.documentName : null, hrOnly: Boolean(citation.hrOnly) }));
      return {
        text: reply.message,
        // The server's page keys decide the buttons, resolved to this role's own routes and filtered like every other action.
        actions: permittedActions(reply.message === WAVI_OUT_OF_SCOPE_REPLY ? [] : reply.actions == null
          ? getRelevantNavigationActions(query, options.role,
            (options.history || []).filter((turn) => turn.sender === 'user' && turn.provenance
              && turn.sessionKey === options.sessionKey).map((turn) => turn.text))
          : resolveWaviActions(reply.actions, options.role, query), options.role),
        source: citations.length ? 'Approved company policies' : undefined,
        sources: citations, knowledgeStatus: reply.knowledgeStatus,
        provenance: reply.historyProvenance, server: true,
        context: null,
      };
    } catch (error) {
      const outcome = chatFailureOutcome(error);
      return { text: outcome.text, error: true, mode: 'limited',
        actions: outcome.retry ? [{ label: 'Try again', query }] : [] };
    }
  }
  return { text: 'Sign in to your My HR account to use Wavy.', error: true, mode: 'limited', actions: [] };
}
