# Maya-1 Neural Voice Server (`maya-research/maya1` + `snac_24khz`)

এই প্যাকেজে আপনার দেওয়া আসল **Maya-1 PyTorch + SNAC 24kHz** কোডটিকে সাজিয়ে একটি প্রোডাকশন-রেডি FastAPI সার্ভার এবং ওয়েব পোর্টাল তৈরি করা হয়েছে, যা **TURFA AI** অ্যান্ড্রয়েড অ্যাপের সাথে সরাসরি কাজ করে।

## ফাইলসমূহ
- `server.py` — আসল `maya-research/maya1` ও `hubertsiuzdak/snac_24khz` ব্যবহার করে তৈরি FastAPI REST API (`/health`, `/tts`, `/synthesize`, `/generate`, `/v1/tts`)।
- `generate_maya1.py` — আপনার দেওয়া স্ট্যান্ডঅ্যালোন স্ক্রিপ্ট (সিনট্যাক্স ও ইনডেন্টেশন ফিক্স করা)।
- `requirements.txt` — `torch`, `transformers`, `snac`, `soundfile`, `accelerate`, `fastapi`, `uvicorn`।
- `Dockerfile` — Hugging Face Spaces (GPU), RunPod, Vast.ai বা নিজের GPU সার্ভারে ডিপ্লয় করার জন্য।
- `../public/maya_voice_api.html` — হোস্ট করার জন্য সম্পূর্ণ HTML ওয়েব পোর্টাল ও লাইভ API টেস্টার।

> **নোট:** `maya-research/maya1` মডেলটি চালানোর জন্য সাধারণত NVIDIA GPU (কমপক্ষে ~12GB–16GB VRAM Recommended, `bfloat16`) প্রয়োজন। স্ট্যাটিক HTML হোস্টিং (যেমন GitHub Pages / Netlify) কেবল ওয়েবসাইট পোর্টালটি হোস্ট করতে পারে; আসল অডিও তৈরি করার জন্য নিচের GPU সার্ভারে `server.py` চালাতে হবে।

## ১. চালানোর নিয়ম

### অপশন ক: লোকাল GPU / RunPod / Vast.ai
```bash
pip install -r requirements.txt
export MAYA_API_KEY="আপনার-পছন্দের-সিকিউর-কি"
python3 server.py
```
সার্ভার চালু হবে: `http://0.0.0.0:8000` (`public/maya_voice_api.html` ফাইলটিকে `index.html` নামে এই ফোল্ডারে রাখলে `/` এ ওয়েবসাইটও খুলবে!)

### অপশন খ: Docker (Hugging Face Spaces / GPU Cloud)
```bash
docker build -t maya1-api .
docker run --gpus all -p 8000:8000 -e MAYA_API_KEY="আপনার-কি" maya1-api
```

### অপশন গ: শুধু একবার টেস্ট করতে (`generate_maya1.py`)
```bash
python3 generate_maya1.py
# output.wav তৈরি হবে (24kHz)
```

## ২. TURFA AI অ্যাপে কানেক্ট করার নিয়ম
1. **Settings ➔ B. Voice Engine**-এ যান এবং **"Maya-1 Voice"** সিলেক্ট করুন।
2. **Endpoint URL**: আপনার সার্ভারের লিংক (যেমন `https://your-gpu-host/tts`)।
3. **Maya API Key**: আপনার সেট করা `MAYA_API_KEY`।
4. **"Connect & Test"** চেপে **"Save & Activate"** করুন।
