import { registerRootComponent } from 'expo';
import React from 'react';
import { Text } from 'react-native';

function Fixture() {
  return React.createElement(Text, null, 'Show Java Hermes fixture');
}

registerRootComponent(Fixture);
