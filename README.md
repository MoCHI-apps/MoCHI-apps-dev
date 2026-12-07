MoCHI is a conference companion for ACM CHI. Explore how human–computer interaction (HCI) research changes over time, find people through shared work, plan your conference, and save moments to revisit afterward. We designed it for CHI attendees, including first-time visitors and people who are blind or have low vision (BLV).

## Watch the demo

<a href="https://youtu.be/_vA8o5hiwrE">
  <picture>
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/competition-demo-thumbnail.jpg">
    <img src="docs/images/competition-demo-preview.gif" alt="Watch the MoCHI demo. The desktop animation builds the Museum floor by floor, then reveals sparkling research streams. A tilted phone beside it shows the Topics view.">
  </picture>
</a>

The five-minute walkthrough follows Fatima, a first-time attendee exploring CHI research and finding people to meet, and Weijun, a BLV researcher using voice assistance on mobile and smart glasses at a poster. It shows desktop and mobile versions of the web app. The CHI 2027 schedule scenes use sandbox data. [Watch on YouTube](https://youtu.be/_vA8o5hiwrE).

## Why a museum for CHI?

CHI’s research grows every year. For a newcomer, finding a paper is only one part of getting oriented. It also helps to see how a topic has changed, who contributed to it, and which work could give you a reason to start a conversation. At the conference, a poster or a quick exchange can spark an idea worth following up on after you get home.

MoCHI makes that research landscape a place you can explore. Each floor of the digital Museum represents a CHI year. You can walk through a year’s work, see a research topic cross several floors, or follow a bridge to the papers that connect two topics. AI helps organize and navigate the literature, and the papers behind those connections give you a way to inspect the evidence yourself. The same journey continues through the conference program, conversations, and the notes you take along the way.

## Before, during, and after CHI

### ![Museum](docs/images/museum-heading.svg) of CHI · Before the conference

- **Works** presents CHI 2023–2026 as a 3D exhibition. Open a year, browse its collection in Tour, Board, or List, and open a paper to read its abstract or save it. The 2027 floor is labeled as a forecast.
- **Topics** shows eight example research streams across the years. Build a stream from a keyword, paper title, author, or institution. Open a bridge to see the papers linking that stream to another topic.
- **Connections** lets you search by topic or name and follow paths between researchers through shared papers. Save a path, paper, or person so you have something specific to bring up when you meet.

### ![Moments](docs/images/moments-heading.svg) of CHI ’27 · During the conference

- **Schedule and My schedule** bring the program, saved sessions, people to meet, and papers to read into the same planning flow. Ask MoCHI for a briefing on the day or what’s next.
- **Circles** gives attendees a place to find small meetups and join discussions. Optional ORCID sign-in supports participation and the sharing of a short profile card.
- **Moments** lets attendees capture an idea while it’s fresh, with a note or poster photo. Voice input helps when typing would interrupt a conversation or a visit to a poster.

### ![Memories](docs/images/memories-heading.svg) of my CHI · After the conference

Revisit the notes, papers, and people you saved. Follow a coauthor network or trace work from nearby universities to see where a conversation could continue. The video uses a proposed Chicago CHI Pod as an example of how a regional trace could help someone prepare a meetup.

We’re exploring a reflection view that could connect what an attendee read, recorded, and discussed over the course of CHI. A map of potential collaborators and local CHI Pods is part of that design direction.

## Accessibility across devices

The web app works on desktop and mobile. It offers keyboard navigation, text commands, read-aloud with captions, adjustable text and speech, high contrast, and reduced motion. The Museum’s list and gallery views provide additional ways to browse the same collection. When configured, the live voice guide can explain what’s on the current screen, including a research topic or the schedule.

The companion smart glasses prototype explores what voice assistance can do while someone is at a poster. In the walkthrough, Weijun asks the glasses to describe a poster, asks where to find the author, and dictates a follow-up. The web app and glasses app can use the same read-only program API. [Program API contract](webapp/docs/api-contract.md).

## <img src="glasses/companion/src/main/res/drawable-nodpi/mochi_mark.png" width="36" height="28" align="middle" alt=""> MoCHI Glasses

MoCHI Glasses brings the conference assistant to a heads-up display. You talk with its Guide through Rokid AR glasses: it answers in your ear, shows short cards in your view, and uses the glasses’ camera to read and watch what you are looking at. Without glasses, it runs on an Android phone alone.

<p align="center">
  <img src="glasses/docs/images/hud.jpg" alt="Three views through the glasses, with green see-through cards over a conference hall. Plan: the Guide asks whether to add Accessibility in Everyday Life on April 14 to My plan, and waits for a spoken yes or no. Look: a frame scans the poster ahead. Watch: the Visual assistant points out a poster on the right that matches your interests." width="760">
</p>

- **Ask about the conference.** Get a briefing on the day, find talks by topic or author, learn where and when someone presents, and keep a personal plan.
- **Look once.** Ask what is in front of you, and the Guide reads the poster, slide, name badge or scene, then answers your follow-up questions.
- **Keep watching.** Tell the Visual assistant what to look for, such as posters that match your interests, and it speaks up when it sees one.
- **Talk your way.** Talk hands-free and interrupt at any time, or use two-finger gestures on the touchpad. A short guided practice teaches them.

Every reply is spoken and every state has a sound, so MoCHI Glasses can be used without looking. Your conversations, saved readings and plan stay on your phone.

To install and set it up, see the [MoCHI Glasses guide](glasses/README.md#get-started).

## How the design evolved

- **Early conference tools.** We began building LLM-assisted conference tools at CSCW 2024 and continued at CSCW 2025 and UbiComp.
- <img src="docs/images/papersclaw-logo.png" width="24" height="24" align="middle" alt=""> **PapersClaw.fun.** Released at CHI 2026, PapersClaw.fun became the foundation for MoCHI.
- <img src="webapp/public/icons/mochi-chi-logo-96.png" width="24" height="24" align="middle" alt=""> **MoCHI.** Feedback from those projects and later conference and campus deployments led us to focus on how attendees make sense of research, find a reason to meet someone, and carry an idea into future work. That direction shaped the Museum’s cross-year streams, Connections’ paths through shared papers, and the tools for recording conference moments.

## Run locally

Use Node.js 20 or later. The server and browser app require no package installation.

```sh
cd webapp
npm test
npm start
```

Open `http://127.0.0.1:8787`. The empty installation exposes the web interface, browser-local notes and photos, and the same-origin programme API. Sign-in and paid AI features are optional.

To build the MoCHI Glasses apps for Android, see [Build](glasses/README.md#build) in the MoCHI Glasses guide.

## Try the app with fictional records

Generate examples locally when you want to test search, paper details, author connections, and the 3D Museum. The generator writes to the ignored `webapp/.data/demo/` directory by default. It refuses to replace existing files.

```sh
npm run demo:data
MOCHI_PROGRAM_FILE=.data/demo/program.json \
MOCHI_MUSEUM_FILE=.data/demo/museum.json \
MOCHI_CORPUS_FILE=.data/demo/corpus.json \
npm start
```

Search Schedule for **Readable navigation** or try **Demo Researcher 1** and **Demo Researcher 3** in Connections.

## Configure an independent instance

Copy `webapp/.env.example` to `webapp/.env`. Relative input paths are resolved from `webapp/`. The optional files below are loaded at startup. Restart to pick up edits.

| Setting | File |
| --- | --- |
| `MOCHI_PROGRAM_FILE` | Programme in `mochi.program.v1` format. Place optional `abstracts.json` with a `byCid` map beside it. |
| `MOCHI_MUSEUM_FILE` | Museum JSON with five floors, work categories and optional topic streams. |
| `MOCHI_CORPUS_FILE` | Paper metadata JSON with a `papers` array for Connections, Community and gallery search. |
| `MOCHI_VIDEOS_FILE` | Optional JSON index of talk videos for the Museum gallery. |
| `MOCHI_GEOGRAPHY_FILE` | Optional JSON array of map outlines for the network view. |

The local generator shows the expected structure of the programme, Museum and paper corpus. The programme API is documented in [the API contract](webapp/docs/api-contract.md).

Files configured as programme or exhibition inputs are **visible to app visitors**. Use material you have permission to publish. Keep credentials, user profiles and participant records outside the web root. Operators can optionally provide their own venue map files under `webapp/public/data/independent/maps/` and reference them from the programme.

Run a separate instance with a persistent `MOCHI_DATA_DIR` outside `webapp/public/` for profiles, Circles, uploaded social photos, reminders and quota counters. The implementation uses files in that directory and needs no database. Use a single writer instance for these stores. Deploy behind HTTPS when enabling sign-in, notifications or browser media features.

Register your own ORCID client and callback, generate a unique session secret and configure your own OpenAI or Azure OpenAI credentials on the server if you want paid features. Server-side ORCID checks and per-account and app-wide daily caps guard paid chat, vision and voice. The guest chat path uses programme rules. For a private instance, set `MOCHI_SITE_PASSWORD` or protect the entire deployment using your host’s access controls.

The code-only package supports local photo capture. Automatic device OCR requires operator-supplied Tesseract assets at `webapp/public/vendor/tesseract/`. Semantic-model weights, embeddings, recorded demos and original branding artwork are absent from the bundle.

## Research background

Yun Huang. 2026. *“AI Scientists” with Productive Friction: Preserving Human Agency in AI-Mediated Research*. Proceedings of the ACM AI Summit 2026. The paper discusses how PapersClaw’s explainable matching and selective disclosure give researchers control over how they connect. In MoCHI, Connections lets attendees inspect the shared papers behind a co-author path before deciding whom to contact. [Paper](https://doi.org/10.1145/3806096.3844855) · [Author’s talk and project notes](https://socioai-sig.github.io/talk/)

## Credits and license

Dr. Yun Huang leads the design and development of MoCHI. The app’s [About page source](webapp/public/js/about.js) preserves team attribution. The web release retains [ConTour notices](webapp/public/vendor/contour/README.md), [Three.js license](webapp/public/vendor/three/LICENSE) and the project’s existing [AGPL-3.0 license](LICENSE). MoCHI Glasses lists its third-party components in [its notices](glasses/THIRD_PARTY_NOTICES.md).

The open-source license applies to the released source code only. Production datasets, research data, user-generated content, private credentials, and hosted services are not included in this release and are subject to separate access policies and licensing terms.

MoCHI used Theorizer as an analytical engine to build the eight sample topics.

Peter Jansen, Peter Clark, Doug Downey, and Daniel S Weld. 2026. [Generating Literature-Driven Scientific Theories at Scale](https://aclanthology.org/2026.acl-long.669/). In Proceedings of the 64th Annual Meeting of the Association for Computational Linguistics (Volume 1: Long Papers), pages 14677–14698, San Diego, California, United States. Association for Computational Linguistics.
