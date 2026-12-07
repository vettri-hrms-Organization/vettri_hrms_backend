# Ask Vettri with Google Gemini

Ask Vettri can use the Google Gemini API instead of a self-hosted Ollama server. The browser still talks only to the
Vettri backend; the backend calls Gemini. Nothing in the frontend changes.

## Setup

1. Create an API key in Google AI Studio (https://aistudio.google.com/apikey).
2. Set these environment variables on the backend service (for example on Render). Never put the key in the frontend,
   in `application.properties`, or in git.

   ```text
   AI_PROVIDER=gemini
   GEMINI_API_KEY=<your key>
   GEMINI_MODEL=gemini-2.5-flash        # any model your key can use
   ```

3. Restart the backend. To go back to Ollama, set `AI_PROVIDER=ollama`.

Optional settings (defaults shown):

```text
GEMINI_MAX_TOKENS=1024
GEMINI_TEMPERATURE=0.2
GEMINI_THINKING_BUDGET=0      # 0 = no thinking (fast, cheaper on quota). Use -1 for models that cannot turn it off.
GEMINI_TIMEOUT=60s
GEMINI_ALLOW_PAY_DATA=false
```

If Gemini is unreachable, out of quota (HTTP 429) or blocks an answer, Ask Vettri shows its normal "assistant
unavailable" reply. Everyday questions (leave balance, payslip, attendance) are answered by Vettri's quick answers
without the model, so they keep working and do not use Gemini quota.

## Privacy: read before using a free key

- On the **free tier**, Google may use prompts and responses to improve its products, and people may review them.
  On a **paid** (billing-enabled) key, Google states it does not use them for that.
- Ask Vettri sends the user's question, recent chat history, a short context note (role, date) and the results of the
  tools the model calls (for example leave balances, attendance summaries, team attendance for managers).
- With `GEMINI_ALLOW_PAY_DATA=false` (default) the salary and payslip tools are never offered to Gemini, and rupee
  amounts (₹, Rs, INR) in any text sent to Gemini are replaced with "[amount hidden]".
- Set `GEMINI_ALLOW_PAY_DATA=true` only with a paid key and after checking that your customer contracts and privacy
  notice (DPDP Act) allow sending this data to Google as a processor.
- Free-tier limits are per minute and per day and change over time; check Google's rate-limit page if users see
  "assistant unavailable" during busy hours.
