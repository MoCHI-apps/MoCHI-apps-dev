/**
 * About and Privacy view (`#/about`, `#/privacy`).
 * Privacy claims are written to match the current web app code — see the draft PR for the file-by-file basis.
 */
export const ABOUT_UPDATED = 'November 30, 2026';

const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

/**
 * source (optional): the loaded programme, for the Credits section —
 * { label, url, revision, fetchedAt, licence, infoUrl, infoLabel } (from M.edition and M.source in app.js).
 */
export function viewAbout(tab = 'about', { source = null } = {}) {
  const isPrivacy = tab === 'privacy';
  return `<article class="settings-page about-page" id="about-page">
  <header class="about-toolbar">
    <div class="about-tabs" role="tablist" aria-label="About and Privacy">
      <a class="about-tab" id="about-tab" href="#/about" role="tab" aria-selected="${isPrivacy ? 'false' : 'true'}" aria-controls="about-panel">About</a>
      <a class="about-tab" id="privacy-tab" href="#/privacy" role="tab" aria-selected="${isPrivacy ? 'true' : 'false'}" aria-controls="about-panel">Privacy</a>
    </div>
  </header>
  <div class="about-panel" id="about-panel" role="tabpanel" aria-labelledby="${isPrivacy ? 'privacy-tab' : 'about-tab'}">
    ${isPrivacy ? privacyHtml() : aboutHtml(source)}
  </div>
</article>`;
}

function aboutHtml(source = null) {
  return `
  <header class="settings-head">
    <h1>About <span class="about-brand-accent">Mo</span>CHI</h1>
    <p class="settings-sub">MoCHI is a companion for experiencing CHI — the ACM CHI Conference on Human Factors in Computing Systems — as a place you can navigate, a history you can revisit, and a community you can think with. MoCHI is a conference companion and research prototype for exploring HCI literature and planning a CHI visit.</p>
  </header>
  <section class="about-card">
    <h2>Three phases of a CHI visit</h2>
    <p>MoCHI is organized around preparing beforehand, being present during the conference, and reflecting afterward.</p>

    <h3><span class="about-brand-accent">Museum</span> of CHIs — before the conference</h3>
    <ul>
      <li>Newcomers browse the Museum of CHI for major streams of research and can build their own streams, by organization, by author, and more.</li>
      <li>Explore co-author paths between two 2027 program attendees and read the shared papers behind each connection (Connections).</li>
    </ul>

    <h3><span class="about-brand-accent">Moments</span> of CHI'27 — during the conference</h3>
    <ul>
      <li>A real-time program, based on pre-conference prep, with brief action items (Schedule and My plan). “Brief me on today” still answers from Ask MoCHI or a command.</li>
      <li>Talk to a guide and take notes by scanning others' name tags and photographing posters. Ask MoCHI saves time-stamped notes on this phone.</li>
    </ul>

    <h3><span class="about-brand-accent">Memories</span> of my CHI — after the conference</h3>
    <p><strong>Planned — not built yet.</strong> Based on each person's reflection, a geolocation map of collaborators and local engagement hubs (like CHI pods). This can be a later output of the notes, photos, and matches already saved on the phone.</p>
  </section>
  <section class="about-card">
    <h2>Team</h2>
    <h3>Faculty</h3>
    <ul>
      <li><strong>Dr. Yun Huang</strong> is an associate professor at the University of Illinois Urbana-Champaign and the sole founder and developer of PapersClaw.fun, a predecessor to MoCHI. As principal investigator, Dr. Huang leads the design and full-stack development of MoCHI's systems and mobile apps.</li>
    </ul>
    <h3>Students</h3>
    <h4>Front-end development and UX research</h4>
    <ul>
      <li><strong>Ziyi Zhang</strong> — Smartglasses app lead. Master's student, University of Illinois Urbana-Champaign.</li>
      <li><strong>Hangyue Zhang</strong> — Web app contributor. Doctoral student, University of Illinois Urbana-Champaign.</li>
    </ul>
    <h4>Accessibility research</h4>
    <ul>
      <li><strong>Weijun Zhang</strong> — Accessibility evaluator. Doctoral student, University of Illinois Urbana-Champaign.</li>
      <li><strong>Sanchita Kamath</strong> — Accessibility evaluator. Doctoral student, University of Illinois Urbana-Champaign.</li>
    </ul>
    <h4>UX design and media</h4>
    <ul>
      <li><strong>Jialuo Yang</strong> — UX evaluator. Doctoral student, University of Illinois Urbana-Champaign.</li>
      <li><strong>Wanqing Ma</strong> — Demo video production. Doctoral student, University of Illinois Urbana-Champaign.</li>
    </ul>
    <h3>External evaluators</h3>
    <ul>
      <li><strong>Yiren Liu</strong> — AI Research Engineer and UIUC SALT Lab alum.</li>
      <li><strong>Sangho Suh</strong> — UX evaluator. Research scientist, Allen Institute for AI (AI2).</li>
    </ul>
    <p>Contact: <a href="mailto:yunhuang@illinois.edu">yunhuang@illinois.edu</a></p>
  </section>
  <section class="about-card" aria-labelledby="about-credits-h" id="about-credits">
    <h2 id="about-credits-h">Credits</h2>
    <p>Programme, abstracts, research topics, talk listings and venue maps are provided by the operator of this installation. They have their own provenance and licence.</p>
    <p>Badge and poster matching, “Last, First” search and calendar export reuse code from the PapersClaw UIST and CSCW apps. The 3D Museum uses Three.js. See the bundled notices.</p>
    <p>MoCHI used <a href="https://github.com/allenai/asta-theorizer" target="_blank" rel="noopener noreferrer">Theorizer</a> as an analytical engine to build the eight sample topics. Peter Jansen, Peter Clark, Doug Downey, and Daniel S. Weld. 2026. Generating Literature-Driven Scientific Theories at Scale. In Proceedings of the 64th Annual Meeting of the Association for Computational Linguistics (Volume 1: Long Papers), pages 14677–14698, San Diego, California, United States. Association for Computational Linguistics. <a href="https://aclanthology.org/2026.acl-long.669/" target="_blank" rel="noopener noreferrer">https://aclanthology.org/2026.acl-long.669/</a>. <a href="https://doi.org/10.18653/v1/2026.acl-long.669" target="_blank" rel="noopener noreferrer">https://doi.org/10.18653/v1/2026.acl-long.669</a>.</p>
    ${source && source.infoUrl ? `<p><a href="${esc(source.infoUrl)}" target="_blank" rel="noopener noreferrer">${esc(source.infoLabel || 'About the programme feed')} ↗</a></p>` : ''}
    <p><a href="#/privacy">Privacy</a> · <a href="#/settings">Settings</a></p>
  </section>`;
}

function privacyHtml() {
  return `
  <header class="settings-head">
    <h1>Privacy</h1>
    <p class="settings-sub">This page describes how the independent MoCHI web app handles data. Ask the operator of this installation about hosting logs and enabled services.</p>
  </header>
  <section class="about-card">
    <h2>Data on this device</h2>
    <p>The browser stores your schedule, saved work, notes, journal photos, settings and search history. You can remove individual items, use the button below, or clear this site's data in your browser. Browser site-data controls also remove Museum view preferences and cached files.</p>

    <h2>Account and social features</h2>
    <p>When the operator enables sign-in, ORCID handles authentication and MoCHI stores a signed session cookie. Sign-in asks you to share your profile card. Use Settings to edit, hide or delete it. Public cards and posts, hosted meetup photos, reactions and discussion replies are stored by this installation. Enabled push reminders share your browser's push subscription and delivery times with the server.</p>

    <h2>External services</h2>
    <p>Optional live voice, generated chat, and photo analysis send the inputs needed for the request to the AI provider configured by the operator. Browser speech recognition may use a service from your browser or device vendor. Connections can query OpenAlex with author names or identifiers. Talk thumbnails and videos can load from external media hosts.</p>

    <p><a href="#/settings/app">Open App settings</a></p>
    <p><button class="btn danger" type="button" data-act="forget">Forget everything on this device</button></p>
    <p><a href="#/about">About MoCHI</a> · <a href="#/settings">Settings</a></p>
  </section>`;
}
