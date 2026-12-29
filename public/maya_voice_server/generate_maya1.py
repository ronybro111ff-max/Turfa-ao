#!/usr/bin/env python3
"""
Maya-1 Standalone Voice Generator (cleaned & syntax-fixed)
Model: maya-research/maya1
Audio Decoder: hubertsiuzdak/snac_24khz (24kHz)
"""

import torch
from transformers import AutoModelForCausalLM, AutoTokenizer
from snac import SNAC
import soundfile as sf

MODEL_ID = "maya-research/maya1"
DECODER_ID = "hubertsiuzdak/snac_24khz"
SAMPLE_RATE = 24000

CODE_START_TOKEN_ID = 128257
CODE_END_TOKEN_ID = 128258
CODE_TOKEN_OFFSET = 128266
SNAC_MIN_ID = 128266
SNAC_MAX_ID = 156937
SNAC_TOKENS_PER_FRAME = 7

SOH_ID = 128259
EOH_ID = 128260
SOA_ID = 128261
BOS_ID = 128000
TEXT_EOT_ID = 128009


def build_prompt(tokenizer, description: str, text: str) -> str:
    """Build formatted prompt for Maya1."""
    soh_token = tokenizer.decode([SOH_ID])
    eoh_token = tokenizer.decode([EOH_ID])
    soa_token = tokenizer.decode([SOA_ID])
    sos_token = tokenizer.decode([CODE_START_TOKEN_ID])
    eot_token = tokenizer.decode([TEXT_EOT_ID])
    bos_token = tokenizer.bos_token or tokenizer.decode([BOS_ID])

    formatted_text = f'<description="{description}"> {text}'

    prompt = (
        soh_token
        + bos_token
        + formatted_text
        + eot_token
        + eoh_token
        + soa_token
        + sos_token
    )
    return prompt


def extract_snac_codes(token_ids: list) -> list:
    """Extract SNAC codes from generated tokens."""
    try:
        eos_idx = token_ids.index(CODE_END_TOKEN_ID)
    except ValueError:
        eos_idx = len(token_ids)

    snac_codes = [
        token_id
        for token_id in token_ids[:eos_idx]
        if SNAC_MIN_ID <= token_id <= SNAC_MAX_ID
    ]
    return snac_codes


def unpack_snac_from_7(snac_tokens: list) -> list:
    """Unpack 7-token SNAC frames to 3 hierarchical levels."""
    if snac_tokens and snac_tokens[-1] == CODE_END_TOKEN_ID:
        snac_tokens = snac_tokens[:-1]

    frames = len(snac_tokens) // SNAC_TOKENS_PER_FRAME
    snac_tokens = snac_tokens[: frames * SNAC_TOKENS_PER_FRAME]

    if frames == 0:
        return [[], [], []]

    l1, l2, l3 = [], [], []

    for i in range(frames):
        slots = snac_tokens[i * 7 : (i + 1) * 7]
        l1.append((slots[0] - CODE_TOKEN_OFFSET) % 4096)
        l2.extend(
            [
                (slots[1] - CODE_TOKEN_OFFSET) % 4096,
                (slots[4] - CODE_TOKEN_OFFSET) % 4096,
            ]
        )
        l3.extend(
            [
                (slots[2] - CODE_TOKEN_OFFSET) % 4096,
                (slots[3] - CODE_TOKEN_OFFSET) % 4096,
                (slots[5] - CODE_TOKEN_OFFSET) % 4096,
                (slots[6] - CODE_TOKEN_OFFSET) % 4096,
            ]
        )

    return [l1, l2, l3]


def main():
    device = "cuda" if torch.cuda.is_available() else "cpu"
    dtype = torch.bfloat16 if device == "cuda" else torch.float32

    print("\n[1/4] Loading Maya1 model...")
    model = AutoModelForCausalLM.from_pretrained(
        MODEL_ID,
        torch_dtype=dtype,
        device_map="auto" if device == "cuda" else None,
        trust_remote_code=True,
    )
    tokenizer = AutoTokenizer.from_pretrained(
        MODEL_ID,
        trust_remote_code=True,
    )
    print(f"Model loaded: {len(tokenizer)} tokens in vocabulary")

    print("\n[2/4] Loading SNAC audio decoder...")
    snac_model = SNAC.from_pretrained(DECODER_ID).eval().to(device)
    print("SNAC decoder loaded")

    description = (
        "Realistic male voice in the 30s age with american accent. "
        "Normal pitch, warm timbre, conversational pacing."
    )
    text = (
        "Hello! This is Maya1 <laugh_harder> the best open source voice AI model with emotions."
    )

    print("\n[3/4] Generating speech...")
    print(f"Description: {description}")
    print(f"Text: {text}")

    prompt = build_prompt(tokenizer, description, text)
    print(f"\nPrompt preview (first 200 chars): {repr(prompt[:200])}")
    print(f"Prompt length: {len(prompt)} chars")

    inputs = tokenizer(prompt, return_tensors="pt", add_special_tokens=False)
    print(f"Input token count: {inputs['input_ids'].shape[1]} tokens")
    inputs = {k: v.to(device) for k, v in inputs.items()}

    with torch.inference_mode():
        outputs = model.generate(
            **inputs,
            max_new_tokens=2048,
            min_new_tokens=28,
            temperature=0.4,
            top_p=0.9,
            repetition_penalty=1.1,
            do_sample=True,
            eos_token_id=CODE_END_TOKEN_ID,
            pad_token_id=tokenizer.pad_token_id or tokenizer.eos_token_id,
        )

    generated_ids = outputs[0, inputs["input_ids"].shape[1] :].tolist()
    print(f"Generated {len(generated_ids)} tokens")

    if CODE_END_TOKEN_ID in generated_ids:
        eos_position = generated_ids.index(CODE_END_TOKEN_ID)
        print(f"EOS token found at position {eos_position}/{len(generated_ids)}")

    snac_tokens = extract_snac_codes(generated_ids)
    print(f"Extracted {len(snac_tokens)} SNAC tokens")

    if len(snac_tokens) < 7:
        print("Error: Not enough SNAC tokens generated")
        return

    levels = unpack_snac_from_7(snac_tokens)
    frames = len(levels[0])
    print(f"Unpacked to {frames} frames (L1={len(levels[0])}, L2={len(levels[1])}, L3={len(levels[2])})")

    codes_tensor = [
        torch.tensor(level, dtype=torch.long, device=device).unsqueeze(0)
        for level in levels
    ]

    print("\n[4/4] Decoding to audio...")
    with torch.inference_mode():
        z_q = snac_model.quantizer.from_codes(codes_tensor)
        audio = snac_model.decoder(z_q)[0, 0].float().cpu().numpy()

    # Trim warmup samples (first 2048 samples)
    if len(audio) > 2048:
        audio = audio[2048:]

    duration_sec = len(audio) / SAMPLE_RATE
    print(f"Audio generated: {len(audio)} samples ({duration_sec:.2f}s)")

    output_file = "output.wav"
    sf.write(output_file, audio, SAMPLE_RATE)
    print(f"Voice generated successfully -> {output_file}")


if __name__ == "__main__":
    main()
