package spectrum255.rogueengine.tool.config;

/** The leaf editors the tree knows how to build. Anything richer is RAW_JSON. */
public enum ValueType {
	INT,
	LONG,
	FLOAT,
	DOUBLE,
	BOOL,
	STRING,
	IDENTIFIER,
	ENUM,
	RAW_JSON
}
