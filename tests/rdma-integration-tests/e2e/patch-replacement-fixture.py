#!/usr/bin/env python3
"""Prepare a V2 fixture; callers restore the original even if building fails."""
from pathlib import Path
import sys
scenario, filename = sys.argv[1:3]
p = Path(filename)
text = p.read_text()
if len(sys.argv) > 3:
    assert text == Path(sys.argv[3]).read_text(), 'Fixture changed; prepare a fresh scenario'
if scenario == 'suspend':
    assert 'suspend-native-v1' in text and 'return n + 1' in text
    text = text.replace('return n + 1', 'return n + 100').replace('): Int = n + 1', '): Int = n + 100')
    text = text.replace('return nativeReplacementPrice(n) + 1', 'return nativeReplacementPrice(n) + 100')
    text = text.replace('return value + 1L', 'return value + 100L').replace('return SuspendReplacementCounter(30)', 'return SuspendReplacementCounter(40)')
    text = text.replace('listOf(1, 2)', 'listOf(100, 200)').replace('mapOf("version" to 1)', 'mapOf("version" to 2)')
    text = text.replace('value += delta + 1', 'value += delta + 100').replace('suspend-native-v1', 'suspend-js-v2')
    text = text.replace('suspend fun replacementUnit(token: String) { delay(5)', 'suspend fun replacementUnit(token: String) { delay(6)')
elif scenario == 'composable':
    assert 'composable-native-v1' in text and 'RememberedComposableSeed(seed + 1)' in text
    text = text.replace('replacementComposableTitle(tag: String, seed: Int = 5)', 'replacementComposableTitle(tag: String, seed: Int = 5, extra: String = ":tail")')
    text = text.replace('RememberedComposableSeed(seed + 1)', 'RememberedComposableSeed(seed + 100)')
    text = text.replace('composable-native-v1:$seed:${remembered.value}', 'composable-js-v2:$seed:${remembered.value}$extra')
    text = text.replace('composable-native-v1', 'composable-js-v2').replace('value + 1L', 'value + 100L')
    text = text.replace('listOf(1, 2)', 'listOf(100, 200)').replace('ComposableProbeValue(1)', 'ComposableProbeValue(100)')
    text = text.replace('mapOf("version" to 1)', 'mapOf("version" to 2)')
    text = text.replace('stable-body-v1:', 'stable-body-v2:')
    text = text.replace('arguments-v1:', 'arguments-v2:')
    text = text.replace('composable-card-native-v1:', 'composable-card-js-v2:')
    text = text.replace('fun label(extra: Int = seed)', 'fun label(extra: Int = seed, bonus: Int = 0)')
    text = text.replace('composable-card-js-v2:${count + extra}', 'composable-card-js-v2:${count + extra + bonus}')
else:
    raise ValueError(scenario)
p.write_text(text)
