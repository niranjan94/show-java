function describe(value, offset) {
  let total = offset;
  while (value > 0) {
    total += value;
    value--;
  }
  return total > 7 ? `large: ${total}` : 'small';
}

function makeFormatter(prefix) {
  return function format(value) {
    try {
      return prefix + describe(value.amount, 2.75);
    } catch (error) {
      return `unavailable: ${error.message}`;
    }
  };
}

function selectLabel(value) {
  switch (value) {
    case 2:
      return 'first';
    case 3:
      return 'second';
    case 4:
      return 'third';
    case 5:
      return 'fourth';
    case 6:
      return 'fifth';
    case 7:
      return 'sixth';
    case 8:
      return 'seventh';
    case 9:
      return 'eighth';
    case 10:
      return 'ninth';
    case 11:
      return 'tenth';
    case 12:
      return 'eleventh';
    default:
      return -17;
  }
}

function selectDirection(value) {
  switch (value) {
    case 'north':
      return 1;
    case 'northeast':
      return 2;
    case 'east':
      return 3;
    case 'southeast':
      return 4;
    case 'south':
      return 5;
    case 'southwest':
      return 6;
    case 'west':
      return 7;
    case 'northwest':
      return 8;
    case 'up':
      return 9;
    case 'down':
      return 10;
    default:
      return 0;
  }
}

globalThis.showJavaHermesFixture = makeFormatter('Hermes 雨 ☂: ');
globalThis.showJavaHermesSwitch = selectLabel;
globalThis.showJavaHermesDirections = selectDirection;
