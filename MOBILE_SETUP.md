# Ultron on your phone (free)

Ultron Mobile is an app you install from Chrome on your Pixel. It runs on Vercel's free plan, so it
works even when every laptop is off. It shares one memory with the laptop Ultron.

**What it does by voice or text:**
- **Gmail:** read, search, label, archive and send. Deleting and sending only happen after you tap Confirm.
- **Calendar:** your events, and adding new ones.
- **YouTube:** search, play, your liked videos, playlists and subscriptions, and summarising any video.
- **Instagram and Facebook Page:** your posts, comments and stats. Replying and posting only happen after you tap Confirm.
- **Telegram:** chat with Ultron from Telegram, and send notes to yourself.
- **WhatsApp and calls:** opens WhatsApp with the message typed in for you, or dials a saved contact.
- **Memory:** "remember…", "from now on…" and saved contacts. These are shared with every laptop running Ultron.

The phone app can't control a laptop or answer calls through Phone Link. The laptop Ultron still does those jobs.

Everything below is free. No card or billing is needed anywhere.

Your keys never go into GitHub. They live only in Vercel's private Environment Variables.

---

## 1. Memory database: Supabase (5 min)
1. Go to https://supabase.com, sign in with GitHub, and create a **New project**. The free plan is fine; pick the Mumbai region.
2. Open **SQL Editor**, paste in the contents of `mobile/supabase.sql`, and click **Run**.
3. Go to **Project Settings → API keys** and copy two values:
   - **Project URL** → this becomes `SUPABASE_URL`
   - **secret key** (or the legacy `service_role` key) → this becomes `SUPABASE_SERVICE_KEY`

## 2. Host the app: Vercel (5 min)
1. Go to https://vercel.com, sign in with GitHub (Hobby, free), and click **Add New → Project**.
2. Import **Yashraj-Bhoite/Ultron**. Private repositories are fine.
3. Set **Root Directory** to `mobile` and leave **Framework** as `Other`.
4. Under **Environment Variables**, add the following:

| Name | Value |
|---|---|
| `APP_PASSWORD` | a long password you choose; the app asks for it once |
| `GEMINI_API_KEY` | your AI Studio key (the free one you already made) |
| `SUPABASE_URL`, `SUPABASE_SERVICE_KEY` | from step 1 |
| `OWNER_NAME` | `Yashraj` |

5. Click **Deploy**. You'll get a link like `https://ultron-xxxx.vercel.app`.
6. Go to **Settings → Environment Variables** and add `PUBLIC_URL` with that exact link.

Whenever you add a variable later, go to **Deployments → ⋯ → Redeploy**.

## 3. Install it on the Pixel
1. Open the link in **Chrome**.
2. Tap **⋮ → Add to Home screen → Install**.
3. Open **Ultron**, enter your app password, and allow the microphone.

Ways to talk to it:
- **Tap the orb** and speak.
- Turn **Hands-free** on, then say **"Ultron …"**. It keeps listening for 30 seconds after each reply.

## 4. Gmail, Calendar and YouTube: Google (10 min, one time)
1. Go to https://console.cloud.google.com and create a project called `Ultron`.
2. Go to **APIs & Services → Library** and enable all three:
   - **Gmail API**
   - **Google Calendar API**
   - **YouTube Data API v3**
3. Set up the **OAuth consent screen** (Google Auth Platform):
   1. Choose **External** and name the app Ultron.
   2. Use yashrajyb000@gmail.com as the support and contact email.
   3. Under **Audience**, add yashrajyb000@gmail.com as a test user.
   4. Click **Publish app**. This matters: while the app is in "Testing", Google signs you out every 7 days. A published personal app keeps working. You'll just see an "unverified app" warning, which is fine because it's your own app.
4. Go to **Clients → Create client** and set it up:
   - **Type:** Web application
   - **Authorized redirect URI:** `https://ultron-xxxx.vercel.app/api/google-callback` (use your link)
5. Copy the **Client ID** and **Client secret** into Vercel as `GOOGLE_CLIENT_ID` and `GOOGLE_CLIENT_SECRET`, then redeploy.
6. In the app, go to **⚙ → Connect Google** and pick your account. On the warning screen, tap **Advanced → Go to Ultron** and allow access.

**More Gmail accounts:** tap the same button again and pick another account. Ultron then searches and follows all of them. Calendar and YouTube use the first one. If the Google app is still in "Testing", add each address as a test user first (step 3).

**Reply drafts:** Ultron writes drafts for new mail from people and leaves them in Gmail › Drafts. It never sends them. Switch this off under **⚙ → Connections**.

## 5. Telegram (5 min, optional)
1. In Telegram, message **@BotFather**, send `/newbot`, and copy the token. It goes in Vercel as `TELEGRAM_BOT_TOKEN`.
2. Message your new bot once. Then open `https://api.telegram.org/bot<TOKEN>/getUpdates` in a browser.
   The number after `"chat":{"id":` is your `TELEGRAM_CHAT_ID`.
3. Pick any random word, for example `ultron7x9secret`, and add it to Vercel as `TELEGRAM_WEBHOOK_SECRET`. Then redeploy.
4. Open this link once, using your own token, app link and secret word:
   `https://api.telegram.org/bot<TOKEN>/setWebhook?url=https://ultron-xxxx.vercel.app/api/telegram&secret_token=<SECRET>`
5. You can now chat with Ultron in Telegram. Ultron only answers your own chat. When something needs confirming, reply **YES**.

## 6. Instagram (one-time, about 10 minutes)
Instagram only lets apps connect to a **Professional account**. Creator and Business accounts are both free.

1. Switch your account: in Instagram, go to **Settings → Account type and tools → Switch to professional account → Creator**.
2. Create the app:
   - Go to https://developers.facebook.com and choose **My Apps → Create app**.
   - Pick the **Other → Business** type, or the "Instagram" use case if it's offered.
3. Set up Instagram login:
   - In the app, go to **Instagram → API setup with Instagram login**.
   - In **Business login settings**, set the **OAuth redirect URI** to: `https://ultron-mobile-seven.vercel.app/api/ig-callback`
   - Add your Instagram account under **Roles → Instagram testers**.
   - Accept the tester invite in Instagram under **Settings → Apps and websites → Tester invites**.
4. Copy two values from **Business login settings**:
   - **Instagram app ID** → add to Vercel as `IG_APP_ID`
   - **Instagram app secret** → add to Vercel as `IG_APP_SECRET`
   Then redeploy.
5. In Ultron, go to **Control Center → Connections → Connect Instagram** and sign in.

Once connected, Ultron can read your posts, likes, comments, followers and DMs. It can also reply to comments and DMs, and post photos, but only after you tap Approve. Your app stays in "development mode", which is allowed for your own account, so no Meta review is needed.

## 7. Share memory with the laptop
On every laptop, add these two lines to `C:\Users\<you>\.openjarvis\cloud-keys.env` and restart Ultron:
```
SUPABASE_URL=...same as Vercel...
SUPABASE_SERVICE_KEY=...same as Vercel...
```
After that, a rule you teach on the laptop shows up on the phone, and the reverse.

---

## Try saying
- "Ultron, any important unread emails?" / "archive all the Amazon promos" / "delete them" → tap Confirm
- "What's on my calendar tomorrow?" / "add gym at 7 pm on Friday"
- "Play lofi beats on YouTube" / "summarise this video <link>" / "what did I like on YouTube recently"
- "How did my last Instagram post do?" / "reply thanks to the first comment" → Confirm
- "Save Rahul's number +91 98…" → "WhatsApp Rahul I'm running late" / "call Rahul"
- "From now on keep answers very short" / "remember my car service is on Saturday" / "what do you remember?" / "forget item 4"

## Free limits
- **Gemini:** free daily requests. If the main model is busy, Ultron switches to a backup model automatically.
- **YouTube:** 10,000 units a day. A search costs 100 units, so about 100 searches a day. Liked videos and playlists cost almost nothing.
- **Vercel Hobby, Supabase Free and Telegram:** far above what one person uses.
- Supabase pauses a free project after a week with no use. Using Ultron counts as use. If it does pause, open supabase.com and click **Restore**.
