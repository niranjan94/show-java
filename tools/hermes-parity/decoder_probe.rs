use hbc_decomp::{
    BytecodeFile, BytecodeFormat, FunctionHeaderLayout, HeaderLayout, Instruction, OperandType,
    OperandValue,
};
use serde_json::{json, Value};
use std::error::Error;
use std::fs::File;
use std::io::{self, BufWriter, Read, Write};
use std::path::Path;

const MAX_FIXTURE_BYTES: u64 = 16 * 1024 * 1024;
const MAX_SWITCH_CASES: u32 = 16384;
const MAGIC: u64 = 0x1F19_03C1_03BC_1FC6;

fn main() -> Result<(), Box<dyn Error>> {
    let path = std::env::args_os().nth(1).ok_or("missing fixture path")?;
    let mut output = BufWriter::new(io::stdout().lock());
    decode_fixture(Path::new(&path), &mut output)?;
    output.flush()?;
    Ok(())
}

fn decode_fixture(input: &Path, output: &mut impl Write) -> Result<(), Box<dyn Error>> {
    let mut bytes = Vec::new();
    File::open(input)?
        .take(MAX_FIXTURE_BYTES + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_FIXTURE_BYTES {
        return Err("fixture exceeds the host test byte limit".into());
    }
    let magic = u64::from_le_bytes(bytes.get(..8).ok_or("truncated magic")?.try_into()?);
    if magic != MAGIC {
        return Err("expected execution-form Hermes bytecode".into());
    }
    let version = u32::from_le_bytes(bytes.get(8..12).ok_or("missing version")?.try_into()?);
    let (header_layout, function_layout) = match version {
        96 => (HeaderLayout::Legacy, FunctionHeaderLayout::Legacy16),
        98 => (HeaderLayout::Modern, FunctionHeaderLayout::Modern12),
        _ => return Err(format!("unverified fixture layout for HBC {version}").into()),
    };
    let format = BytecodeFormat::for_version(version)?;
    let file = BytecodeFile::parse_with_layout(&bytes, header_layout, function_layout)?;
    write_record(output, json!(["version", version]))?;
    for definition in &format.definitions {
        let roles: Vec<_> = definition
            .operand_types
            .iter()
            .copied()
            .map(operand_role)
            .collect();
        let size = 1 + definition
            .operand_types
            .iter()
            .copied()
            .map(operand_width)
            .sum::<usize>();
        write_record(
            output,
            json!(["opcode", definition.opcode, size, definition.name, roles]),
        )?;
    }
    for (id, entry) in file.strings.iter().enumerate() {
        write_record(output, json!(["string", id, entry.is_utf16, entry.value]))?;
    }
    for header in &file.function_headers {
        let id = header.function_id();
        let name = &file
            .string_at(header.function_name())
            .ok_or("invalid function name")?
            .value;
        write_record(
            output,
            json!([
                "function",
                id,
                header.offset(),
                header.bytecode_size_in_bytes(),
                name
            ]),
        )?;
        for instruction in file.decode_function_instructions(&format, id)? {
            let definition = &format.definitions[instruction.opcode as usize];
            let operands = instruction
                .operands
                .iter()
                .map(|operand| {
                    let numeric = match operand.value {
                        OperandValue::U8(value) => u64::from(value),
                        OperandValue::U16(value) => u64::from(value),
                        OperandValue::U32(value) => u64::from(value),
                        OperandValue::I8(value) => u64::from(value as u8),
                        OperandValue::I32(value) => i64::from(value) as u64,
                        OperandValue::F64(value) => value.to_bits(),
                    };
                    match operand.ty {
                        OperandType::Addr8 | OperandType::Addr32 => {
                            let delta = match operand.value {
                                OperandValue::I8(value) => i64::from(value),
                                OperandValue::I32(value) => i64::from(value),
                                _ => unreachable!("address operand must be signed"),
                            };
                            json!(["jump", i64::from(instruction.offset) + delta])
                        }
                        kind => json!([operand_role(kind), numeric]),
                    }
                })
                .collect::<Vec<_>>();
            write_record(
                output,
                json!([
                    "instruction",
                    instruction.offset,
                    instruction.length,
                    instruction.opcode,
                    definition.name,
                    operands
                ]),
            )?;
            if let Some(table) =
                switch_table(&bytes, header.offset(), &instruction, &definition.name)?
            {
                write_record(output, table)?;
            }
        }
    }
    Ok(())
}

fn operand_role(kind: OperandType) -> &'static str {
    match kind {
        OperandType::Addr8 | OperandType::Addr32 => "jump",
        OperandType::Reg8 | OperandType::Reg32 => "register",
        OperandType::UInt8S | OperandType::UInt16S | OperandType::UInt32S => "string",
        _ => "value",
    }
}

fn operand_width(kind: OperandType) -> usize {
    match kind {
        OperandType::Reg8 | OperandType::UInt8 | OperandType::UInt8S | OperandType::Addr8 => 1,
        OperandType::UInt16 | OperandType::UInt16S => 2,
        OperandType::Reg32
        | OperandType::UInt32
        | OperandType::UInt32S
        | OperandType::Addr32
        | OperandType::Imm32 => 4,
        OperandType::Double => 8,
    }
}

fn switch_table(
    bytes: &[u8],
    function_start: u32,
    instruction: &Instruction,
    opcode: &str,
) -> Result<Option<Value>, Box<dyn Error>> {
    let unsigned = |index: usize| {
        instruction
            .operands
            .get(index)
            .and_then(|operand| operand.value.as_u32())
            .ok_or("invalid switch table operand")
    };
    let (kind, delta, first, count, stride) = match opcode {
        "SwitchImm" | "UIntSwitchImm" => {
            let first = unsigned(3)?;
            let count = unsigned(4)?
                .checked_sub(first)
                .and_then(|span| span.checked_add(1))
                .ok_or("invalid numeric switch range")?;
            ("number", unsigned(1)?, first, count, 4)
        }
        "StringSwitchImm" => ("string", unsigned(2)?, 0, unsigned(4)?, 8),
        _ => return Ok(None),
    };
    if count > MAX_SWITCH_CASES {
        return Err("fixture switch table exceeds host test limit".into());
    }
    let table_start =
        (u64::from(function_start) + u64::from(instruction.offset) + u64::from(delta) + 3) & !3;
    let start = usize::try_from(table_start)?;
    let end = start
        .checked_add(count as usize * stride)
        .ok_or("switch table size overflow")?;
    let bytes = bytes.get(start..end).ok_or("switch table out of range")?;
    let mut cases = Vec::new();
    for (index, entry) in bytes.chunks_exact(stride).enumerate() {
        let branch = i32::from_le_bytes(entry[stride - 4..].try_into()?);
        cases.push((first + index as u32, branch));
    }
    Ok(Some(json!(["switch", kind, delta, cases])))
}

fn write_record(output: &mut impl Write, value: Value) -> io::Result<()> {
    serde_json::to_writer(&mut *output, &value)?;
    writeln!(output)
}
