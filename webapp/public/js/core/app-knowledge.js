/**
 * What the guide knows about MoCHI itself (Yun 2026-12-04): every view, how to use it, sign-in, saving, privacy.
 * Pure (no DOM), so the server puts the compact version into the live voice instructions and the phone answers
 * "how do I…" questions from the same text. Facts about the app only; programme facts come from lookup_program.
 *
 * userContextText() turns what this phone has saved (from app.js) into a short summary the guide can read at any
 * time, so it can explain the present view with the attendee's own saves in mind.
 */

/** One entry per topic. `views` ties a topic to the view keys in view-assistant.js. */
export const APP_KNOWLEDGE = [
  {
    id: 'overview', title: 'What MoCHI is', views: ['about', 'other'],
    keywords: 'mochi app what is this about purpose companion overview phases before during after',
    text: 'MoCHI is a companion app for the ACM CHI conference. It follows three phases of a visit: before the conference, the Museum of CHI and Connections help you prepare; during it, the Schedule, Circles and Moments help you be there; after it, Memories of CHI is planned but not built yet. The tabs are Connections, Museum, Schedule, Circles and Moments. The voice button at the top right is this guide, on every page. Your profile and Settings are under your account at the top right.',
  },
  {
    id: 'guide', title: 'The voice guide', views: [],
    keywords: 'guide assistant voice talk speak button wave end call how do you work help what can you do',
    text: 'The guide is the voice button at the top right, shaped like a sound wave. Tap it to start talking. It becomes End call while you’re connected. It needs ORCID sign-in. It knows which page you are on, can explain it, read what is on screen, search, open other pages, and save or remove things. Before any change it asks you to confirm, and nothing changes until you say yes. It answers programme questions, such as when a keynote is, from the official programme.',
  },
  {
    id: 'voice-interruptions', title: 'Voice interruptions', views: [],
    keywords: 'interrupt interruptions talking speaking finish reply listen voice settings turn off',
    text: 'You can interrupt a live MoCHI reply by speaking. To hear the full reply first, turn off Allow voice interruptions under Settings, App settings, Voice and audio. The change applies to your next live call.',
  },
  {
    id: 'signin', title: 'Signing in with ORCID', views: ['settings'],
    keywords: 'sign in login log in orcid account id register create sign out why',
    text: 'Signing in uses ORCID, a free researcher iD anyone can create at orcid.org. Sign in from Settings or from the sheet that appears when something needs it. Signing in is needed for the voice guide, for posting or joining a circle, and for showing your card to others. In Connections it also lets your non-CHI papers help find more ways to connect. MoCHI keeps only your ORCID iD, public name and the profile you choose; your saves stay on this phone.',
  },
  {
    id: 'connections', title: 'Connections', views: ['community'],
    keywords: 'connections co-author coauthor network path who to meet people researchers keywords names map star save path bookmark paper show all',
    text: 'Connections finds people to meet. Start with research keywords, such as accessibility XR, or with names; separate names with commas, and pick from the suggestions while typing. The people who publish most on those appear. If two authors share a name, skip the one you do not mean. Then enter your own name: MoCHI draws your shortest co-author paths to each of them through recent CHI papers. Tap a link to see the paper behind it and bookmark it; tap a person to star them to meet. Star a path to save it. Saved connections, Saved authors and Saved papers are listed below the map, and Show all draws your saved paths again after a reload.',
  },
  {
    id: 'museum', title: 'Museum of CHI', views: ['museum'],
    keywords: 'museum tower floors years history streams trace topic explore list colour color key video',
    text: 'The Museum of CHI is a 3D tower with one floor per CHI year. Use the year buttons to move between floors, step inside a floor to see its works and talk videos, Explore as list to go through them floor by floor, and Trace your own topic to follow a topic across the years. The colour key shows the research streams. You can save Museum papers; they join your saved papers.',
  },
  {
    id: 'schedule', title: 'Schedule and My schedule', views: ['schedule', 'session', 'item', 'person'],
    keywords: 'schedule program programme sessions day time room search filter my schedule plan save session paper author conflicts reminders',
    text: 'The Schedule lists every session by day and time. Search sessions, papers or authors, filter the list, and open a session, paper or author page for details. Save a session to put it in My schedule, which shows your saved sessions and flags overlaps. Papers you bookmarked in Connections that are not on this conference\'s schedule are under Papers to read. You can turn on a reminder for a saved session; reminders are listed on your profile.',
  },
  {
    id: 'circles', title: 'Circles', views: ['circle'],
    keywords: 'circles meetup lunch coffee dinner research chat join leave watch interested post create host seats',
    text: 'Circles are small meetups attendees post, such as lunch, coffee or a research chat, grouped by day and start time. You can read them without signing in. Joining, marking I\'m interested, or posting your own needs ORCID sign-in. To post, describe it in one sentence, for example Thai lunch tomorrow at 12:30 for six in the lobby; the guide fills in the form as a draft and posts only after you say yes.',
  },
  {
    id: 'moments', title: 'Moments', views: ['guide'],
    keywords: 'moments notebook notes journal photos poster badge scan log memory diary',
    text: 'Moments is your notebook for the conference: time-stamped notes, and photos of posters and name badges you scanned, newest last. MoCHI reads a badge or poster on the phone and links it to the matching author or paper. Notes and photos stay on this phone, and you can delete any of them.',
  },
  {
    id: 'scan', title: 'Scan', views: ['scan'],
    keywords: 'scan camera photo badge name tag poster read ocr',
    text: 'Scan takes a photo of a name badge or a poster. Reading happens on the phone, then MoCHI matches the name or poster to the programme and can save it to Moments. No face recognition, and the photo is not uploaded.',
  },
  {
    id: 'profile', title: 'Profile, alerts and Settings', views: ['settings'],
    keywords: 'settings profile bio ribbons visibility show me card alerts reminders appearance theme text size contrast voice read aloud forget everything',
    text: 'Settings has sign-in, your profile card (name, short bio and ribbons, shown to others only while Show me is on), your alerts and numbered upcoming reminders, appearance (theme, larger text, high contrast, reduced motion), voice and read-aloud choices, and Forget everything on this device, which deletes what MoCHI keeps on this phone.',
  },
  {
    id: 'privacy', title: 'Privacy and your data', views: ['about'],
    keywords: 'privacy data stored where phone device upload tracking delete forget cookie server',
    text: 'Your plan, saves, notes, photos and settings stay in this browser on this phone; MoCHI has no account storage for them. There is no advertising or tracking. Signing in sets one cookie with your ORCID session. Voice calls go to the speech service only while a call is on. Forget everything in Settings deletes what MoCHI keeps here.',
  },
  {
    id: 'about', title: 'About MoCHI and the team', views: ['about'],
    keywords: 'team who made built research illinois credits contact',
    text: 'MoCHI is a conference companion and research prototype for exploring HCI literature and planning a CHI visit, led by Yun Huang at the University of Illinois Urbana-Champaign, with student researchers, accessibility evaluators and outside evaluators. The About page lists the team and the credits for the programme data.',
  },
];

const fold = (s) => String(s || '').toLowerCase().normalize('NFKD').replace(/[̀-ͯ]/g, '').replace(/[^a-z0-9 ]+/g, ' ');
const STOP = new Set('a an the to of and or for in on at is are do does how what i me my you your can this that it with use using where why when'.split(' '));

/** The topics that best answer `question`, most relevant first (keyword overlap with title, keywords and text). */
export function searchAppKnowledge(question = '', { view = '', limit = 2 } = {}) {
  const words = fold(question).split(/\s+/).filter((w) => w.length > 1 && !STOP.has(w));
  const scored = APP_KNOWLEDGE.map((k) => {
    const head = fold(`${k.title} ${k.keywords}`);
    const body = fold(k.text);
    let score = 0;
    for (const w of words) {
      const stem = w.replace(/(ing|es|s)$/, '');
      if (new RegExp(`\\b${stem}`).test(head)) score += 3;
      else if (new RegExp(`\\b${stem}`).test(body)) score += 1;
    }
    if (view && k.views.includes(view)) score += words.length ? 1 : 2;
    return { k, score };
  }).filter((x) => x.score > 0).sort((a, b) => b.score - a.score);
  return scored.slice(0, limit).map((x) => x.k);
}

/** The topic for one view, if there is one. */
export function knowledgeForView(view = '') {
  return APP_KNOWLEDGE.find((k) => k.views.includes(view)) || null;
}

/** Every topic as one block for the live voice instructions. */
export function appKnowledgeText() {
  return APP_KNOWLEDGE.map((k) => `${k.title}: ${k.text}`).join('\n');
}

const listOf = (titles, max = 3) => {
  const t = (titles || []).map((x) => String(x || '').trim()).filter(Boolean);
  if (!t.length) return '';
  return t.slice(0, max).map((x) => `“${x.length > 70 ? `${x.slice(0, 67)}…` : x}”`).join(', ') + (t.length > max ? `, and ${t.length - max} more` : '');
};
const count = (n, one, many = `${one}s`) => `${n} ${n === 1 ? one : many}`;

/**
 * The attendee's own context, from what app.js reads on this phone:
 *   { signedIn, name, sessions: [titles], papers: [titles], authors: [names], paths: [ 'A → B → C' ],
 *     notes: n, lastNotes: [text], photos: n, reminders: n, circles: [titles] }
 * Returns plain sentences. Names and titles are the attendee's own saves, so the guide may read them back.
 */
export function userContextText(u = {}) {
  const parts = [];
  parts.push(u.signedIn ? `Signed in with ORCID${u.name ? ` as ${u.name}` : ''}.` : 'Not signed in.');
  const s = u.sessions || [], p = u.papers || [], a = u.authors || [], c = u.paths || [], ci = u.circles || [];
  parts.push(s.length ? `My schedule: ${count(s.length, 'saved session')}: ${listOf(s)}.` : 'My schedule is empty.');
  if (p.length) parts.push(`Saved papers: ${p.length}: ${listOf(p)}.`);
  if (a.length) parts.push(`Saved authors: ${a.length}: ${listOf(a, 4)}.`);
  if (c.length) parts.push(`Saved connections: ${c.length}: ${listOf(c, 2)}.`);
  if (ci.length) parts.push(`Circles joined or watched: ${ci.length}: ${listOf(ci)}.`);
  if (u.reminders) parts.push(`${count(u.reminders, 'reminder')} on.`);
  const notes = Number(u.notes) || 0, photos = Number(u.photos) || 0;
  if (notes || photos) parts.push(`Moments: ${count(notes, 'note')}${photos ? `, ${count(photos, 'photo')}` : ''}${(u.lastNotes || []).length ? `; latest: ${listOf(u.lastNotes, 2)}` : ''}.`);
  else parts.push('Moments is empty.');
  return parts.join(' ').slice(0, 1400);
}

/** The part of the attendee's context that matters on one view (one short sentence, or ''). */
export function userContextForView(view = '', u = {}) {
  const n = (x) => (x || []).length;
  switch (view) {
    case 'community': {
      const bits = [];
      if (n(u.paths)) bits.push(count(n(u.paths), 'saved connection'));
      if (n(u.authors)) bits.push(count(n(u.authors), 'saved author'));
      if (n(u.papers)) bits.push(count(n(u.papers), 'saved paper'));
      return bits.length ? `You have ${bits.join(', ')}, listed below the map.` : 'You have not saved anything here yet.';
    }
    case 'schedule': case 'session': case 'item': case 'person':
      return n(u.sessions) ? `My schedule has ${count(n(u.sessions), 'session')}${u.reminders ? `, with ${count(u.reminders, 'reminder')} on` : ''}.` : 'My schedule is empty so far.';
    case 'circle':
      return n(u.circles) ? `You are in or watching ${count(n(u.circles), 'circle')}.` : '';
    case 'guide': {
      const notes = Number(u.notes) || 0, photos = Number(u.photos) || 0;
      return notes || photos ? `You have ${count(notes, 'note')}${photos ? ` and ${count(photos, 'photo')}` : ''} here.` : 'Nothing saved here yet.';
    }
    case 'museum':
      return n(u.papers) ? `You have ${count(n(u.papers), 'saved paper')}.` : '';
    case 'settings':
      return u.signedIn ? `You are signed in${u.name ? ` as ${u.name}` : ''}.` : 'You are not signed in.';
    default: return '';
  }
}
