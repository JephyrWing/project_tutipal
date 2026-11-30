"""PT-88 주관식 채점 QLoRA 학습·변환 스크립트.

무거운 의존성(torch·transformers·peft 등)은 requirements-train.txt 로 따로 설치하고, 각 스크립트의 main() 안에서만
import 한다. 순수 로직은 core.py 에 두어 torch 없이 테스트한다.
"""
