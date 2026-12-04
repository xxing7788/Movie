"""Compatibility name for the strict full builder; no unverified native fallback.

For a code-only update use build_verified_tv_update.py with an explicit pinned
baseline and complete verification, not implicit recovery from dist/.
"""
import os
from build_android import main

if __name__ == '__main__':
    if os.environ.get('MARCOMOVIE_REUSE_RESOURCES') == '1':
        raise SystemExit('Unverified resource reuse is retired. Use build_verified_tv_update.py with --verified and a pinned baseline, or android_pipeline.py for a full build.')
    main()
